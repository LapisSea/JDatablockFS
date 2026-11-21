package com.lapissea.dfs.inspect;

import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.iterableplus.Iters;
import com.lapissea.util.LogUtil;
import com.lapissea.util.UtilL;
import com.lapissea.util.function.UnsafeConsumer;
import com.lapissea.util.function.UnsafeFunction;
import com.lapissea.util.function.UnsafeSupplier;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static com.lapissea.dfs.inspect.IPC.SERVER;

public final class DBLogIngestServer{
	
	private static final boolean BUFFER_WRITE       = true;
	private static final int     STORE_BATCH_FRAMES = 64;
	private static final long    STORE_BATCH_BYTES  = 8*1024*1024;
	
	private static final class StoredSession implements SessionSetView.SessionView{
		
		final    String  name;
		final    FrameDB frameDB;
		volatile int     frameCountV;
		
		@Override
		public long dependenciesVersion(){ return frameDB.dependenciesVersion(); }
		@Override
		public Optional<FrameDB.OptimizationStatus> optimizationStatus(){ return Optional.of(frameDB.optimizationStatus()); }
		@Override
		public Optional<FrameDependencies.Reconstruction> measureReconstruction(int index) throws IOException{ return Optional.of(frameDB.measureReconstruction(name, index)); }
		@Override
		public Optional<List<FrameDependencies.Frame>> dependencies() throws IOException{ return Optional.of(frameDB.dependencies(name)); }
		private StoredSession(String name, FrameDB frameDB) throws IOException{
			this.name = name;
			this.frameDB = frameDB;
			refreshFrameCount();
		}
		void refreshFrameCount() throws IOException{ frameCountV = Math.toIntExact(frameDB.sequenceInfo(name).frameCount()); }
		void setFrameCount(long count)             { frameCountV = Math.toIntExact(count); }
		
		@Override
		public String name(){
			return name;
		}
		@Override
		public int frameCount(){
			return frameCountV;
		}
		@Override
		public SessionSetView.FrameData getFrameData(int id){
			try{
				var frame = frameDB.resolveIndex(name, id);
				if(frame == null){
					LogUtil.println("INVALID FRAME DATA:", name, id);
					return SessionSetView.FrameData.EMPTY;
				}
				return new SessionSetView.FrameData(MemoryData.viewOf(frame.data()), frame.writes(), frame.stacktrace(), frame.writeIntervalNanos());
			}catch(IOException e){
				throw new RuntimeException(e);//TODO
			}
		}
	}
	
	private final class Connection implements Closeable{
		private final Map<String, Session> sessions = new HashMap<>();
		private final Lock                 lock     = new ReentrantLock();
		
		private Thread thread;
		
		private final Socket           managementSocket;
		private final DataInputStream  in;
		private final DataOutputStream out;
		
		private Connection(Socket managementSocket) throws IOException{
			this.managementSocket = managementSocket;
			in = new DataInputStream(managementSocket.getInputStream());
			out = new DataOutputStream(managementSocket.getOutputStream());
		}
		
		private boolean processConnection() throws IOException{
			thread = Thread.currentThread();
			
			IPC.MSGConnection command;
			try{
				command = IPC.readEnum(in, IPC.MSGConnection.class);
			}catch(EOFException|SocketException e){
				SERVER.info("Ending connection with port {}#yellow because the stream ended", managementSocket.getPort());
				return true;
			}
			
			switch(command){
				case END -> {
					SERVER.info("Ending connection with port {}#green as requested", managementSocket.getPort());
					return true;
				}
				case REQUEST_SESSION -> handleRequest();
			}
			
			return false;
		}
		
		boolean hasSession(String name){
			lock.lock();
			try{
				var ses = sessions.get(name);
				if(ses == null) return false;
				if(ses.closeRequested){
					try{
						lock.unlock();
						try{
							ses.exec.awaitTermination(1, TimeUnit.DAYS);
							while(sessions.get(name) == ses){
								Thread.sleep(1);
							}
						}finally{
							lock.lock();
						}
					}catch(InterruptedException e){
						throw new RuntimeException(e);
					}
					return false;
				}
				return true;
			}finally{
				lock.unlock();
			}
		}
		
		private void handleRequest() throws IOException{
			var name = IPC.readString(in);
			
			if(isSessionActive(name)){
				SERVER.warn("Session named {}#red requested but already exists and is active!", name);
				IPC.writeEnum(out, IPC.MSGConnection.NACK, true);
				return;
			}
			
			SERVER.info("Session named {}#green requested", name);
			IPC.writeEnum(out, IPC.MSGConnection.ACK, true);
			
			//noinspection resource
			var sessionReceiver = new ServerSocket(0);
			IPC.writePortNum(out, sessionReceiver.getLocalPort(), true);
			
			CompletableFuture.runAsync(() -> {
				try(var socket = sessionReceiver.accept();
				    var session = new Session(getStoredSession(name), socket)){
					
					lock.lock();
					try{
						sessions.put(name, session);
					}finally{
						lock.unlock();
					}
					modId.incrementAndGet();
					
					SERVER.info("Session {}#green connected! Ready for commands.", name);
					
					while(true){
						var close = session.process(modId);
						modId.incrementAndGet();
						if(close) break;
					}
					
				}catch(SocketException e){
					if(e.getMessage().equals("Socket closed")){
						SERVER.warn("[{}#yellow] Socket closed...", name);
					}else{
						e.printStackTrace();
					}
				}catch(Throwable e){
					e.printStackTrace();
				}finally{
					UtilL.closeSilently(sessionReceiver);
					lock.lock();
					try{
						sessions.remove(name);
					}finally{
						lock.unlock();
					}
					modId.incrementAndGet();
					
					SERVER.info("[{}#yellow] Session ended", name);
				}
			}, Thread.ofPlatform().name("Session: " + name)::start);
		}
		private StoredSession getStoredSession(String name) throws IOException{
			StoredSession storedSession;
			synchronized(storedSessions){
				storedSession = storedSessions.get(name);
				if(storedSession == null){
					storedSessions.put(name, storedSession = new StoredSession(name, getDB()));
				}
			}
			return storedSession;
		}
		
		public Set<String> sessionNames(){
			return sessions.keySet();
		}
		
		@Override
		public void close(){
			thread.interrupt();
			lock.lock();
			try{
				for(Session value : sessions.values()){
					value.close();
				}
				sessions.clear();
			}finally{
				lock.unlock();
			}
			UtilL.closeSilently(managementSocket);
			
		}
	}
	
	private final class Session implements Closeable{
		
		public final StoredSession storedSession;
		
		private final Socket           socket;
		private final DataInputStream  in;
		private final DataOutputStream out;
		
		private Thread  processThread;
		private boolean closeRequested;
		
		private final ThreadPoolExecutor exec = new ThreadPoolExecutor(
			0, 1,
			5, TimeUnit.SECONDS,
			new ArrayBlockingQueue<>(2000),
			Thread.ofPlatform().name("DB-ingest-", 1).factory(),
			(r, executor) -> {
				try{
					executor.getQueue().put(r); // blocks
				}catch(InterruptedException e){
					Thread.currentThread().interrupt();
					throw new RejectedExecutionException(e);
				}
			}
		);
		
		private Session(StoredSession storedSession, Socket socket) throws IOException{
			this.storedSession = storedSession;
			this.socket = socket;
			in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
			out = new DataOutputStream(socket.getOutputStream());
		}
		
		private boolean process(AtomicLong modId) throws IOException{
			processThread = Thread.currentThread();
			if(processThread.isInterrupted()){
				return true;
			}
			
			var name    = storedSession.name;
			var frameDB = storedSession.frameDB;
			
			IPC.MSGSession cmd;
			try{
				cmd = IPC.readEnum(in, IPC.MSGSession.class);
			}catch(EOFException|SocketException e){
				SERVER.info("[{}#red] Ending session because the stream ended", name);
				return true;
			}
			
			switch(cmd){
				case FRAME_FULL -> {
					frameDB.noteIngest();
					var frame = IPC.readFullFrame(in);
					ackNow(out);
					SERVER.trace("[{}#green] Frame received: {}#green", name, frame);
					queueFrame(modId, frame);
				}
				case FRAME_DIFF -> {
					frameDB.noteIngest();
					var frame = IPC.readDiffFrame(in);
					ackNow(out);
					SERVER.trace("[{}#green] Frame received: {}#green\n  as: {}#blue", name, frame, (Supplier<Object>)() -> {
						try{
							return frameDB.resolve(name, frame.uid());
						}catch(IOException e){
							throw new RuntimeException(e);
						}
					});
					queueFrame(modId, frame);
				}
				case END -> {
					SERVER.info("[{}#green] Ending session as requested", name);
					closeRequested = true;
					return true;
				}
				case CLEAR -> {
					SERVER.trace("[{}#green] Clearing session", name);
					execDB(modId, db -> {
						db.clear(name);
						storedSession.refreshFrameCount();
					});
					ackNow(out);
				}
				case DELETE -> {
					execDBInQueue(db -> {
						db.clear(name);
						storedSession.refreshFrameCount();
						return null;
					});
					synchronized(storedSessions){ storedSessions.remove(name, storedSession); }
					modId.incrementAndGet();
					closeRequested = true;
					ackNow(out);
					return true;
				}
				case READ_FULL -> {
					long uid = in.readLong();
					var  sf  = execDBInQueue(db -> db.resolve(name, uid));
					if(sf == null){
						SERVER.info("[{}#green] Requested to read frame of ID: {}#red", name, uid);
						IPC.writeEnum(out, IPC.MSGSession.NACK, true);
						return true;
					}
					SERVER.trace("[{}#green] Sending full frame of ID: {}#green", name, uid);
					
					IPC.writeEnum(out, IPC.MSGSession.FRAME_FULL, false);
					IPC.writeFullFrame(out, sf);
					out.flush();
				}
				case READ_STATS -> {
					ackNow(out);
					var info = execDBInQueue(db -> db.sequenceInfo(name));
					IPC.writeStats(out, info);
					out.flush();
				}
				default -> {
					SERVER.warn("[{}#green] Unrecognized frame type: {}", name, cmd);
					IPC.writeEnum(out, IPC.MSGSession.NACK, true);
					return true;
				}
			}
			return false;
		}
		
		private record PendingFrame(long epoch, IPC.SendFrame frame){ }
		
		private final ConcurrentLinkedQueue<PendingFrame> pendingFrames = new ConcurrentLinkedQueue<>();
		private final AtomicLong                          commandEpoch  = new AtomicLong();
		
		private void queueFrame(AtomicLong modId, IPC.SendFrame frame){
			if(!BUFFER_WRITE){
				execDB(modId, db -> storedSession.setFrameCount(db.store(storedSession.name, frame)));
				return;
			}
			long epoch = commandEpoch.get();
			pendingFrames.add(new PendingFrame(epoch, frame));
			exec.execute(() -> {
				var  batch = new ArrayList<IPC.SendFrame>();
				long bytes = 0;
				while(batch.size()<STORE_BATCH_FRAMES && bytes<STORE_BATCH_BYTES){
					var next = pendingFrames.peek();
					if(next == null || next.epoch != epoch) break;
					pendingFrames.poll();
					batch.add(next.frame);
					bytes += switch(next.frame){
						case IPC.FullFrame f -> f.data().length;
						case IPC.DiffFrame f -> {
							long sum = 0;
							for(var part : f.parts()) sum += part.data().length;
							yield sum;
						}
					};
				}
				if(batch.isEmpty()) return;
				storeBatch(batch);
				modId.incrementAndGet();
			});
		}
		
		private void storeBatch(List<IPC.SendFrame> batch){
			var db   = storedSession.frameDB;
			var name = storedSession.name;
			try{
				storedSession.setFrameCount(db.storeAll(name, batch));
				return;
			}catch(IOException|RuntimeException e){
				if(batch.size() == 1){
					reportStoreFailure(batch.getFirst(), e);
					return;
				}
			}
			
			for(var frame : batch){
				try{
					storedSession.setFrameCount(db.store(name, frame));
				}catch(IOException|RuntimeException e){
					reportStoreFailure(frame, e);
				}
			}
		}
		private void reportStoreFailure(IPC.SendFrame frame, Throwable e){
			SERVER.warn("[{}#red] Failed to store frame #{}", storedSession.name, frame.uid());
			e.printStackTrace();
		}
		
		private void execDB(AtomicLong modId, UnsafeConsumer<FrameDB, IOException> action){
			commandEpoch.incrementAndGet();
			Runnable r = () -> {
				try{
					action.accept(storedSession.frameDB);
				}catch(IOException|RuntimeException e){
					SERVER.warn("[{}#red] Database command failed", storedSession.name);
					e.printStackTrace();
					return;
				}
				modId.incrementAndGet();
			};
			if(!BUFFER_WRITE){
				r.run();
				return;
			}
			exec.execute(r);
		}
		private <T> T execDBInQueue(UnsafeFunction<FrameDB, T, IOException> action){
			commandEpoch.incrementAndGet();
			Supplier<T> r = () -> {
				try{
					return action.apply(storedSession.frameDB);
				}catch(IOException e){
					throw UtilL.uncheckedThrow(e);
				}
			};
			if(!BUFFER_WRITE){
				return r.get();
			}
			return CompletableFuture.supplyAsync(r, exec).join();
		}
		private static void ackNow(DataOutputStream out) throws IOException{
			try{
				IPC.writeEnum(out, IPC.MSGSession.ACK, true);
			}catch(IOException e){
				throw new IOException("Failed to ack", e);
			}
		}
		
		public void close(){
			closeRequested = true;
			if(processThread != null) processThread.interrupt();
			UtilL.closeSilently(socket);
			Thread.interrupted();
			exec.close();
		}
	}
	
	private volatile boolean                  run         = true;
	private final    Map<Integer, Connection> connections = new LinkedHashMap<>();
	
	private final    int                                  port;
	private final    UnsafeSupplier<FrameDB, IOException> frameDBInit;
	private volatile FrameDB                              db;
	private volatile ServerSocket                         serverSocket;
	private final    CompletableFuture<Integer>           listening = new CompletableFuture<>();
	public CompletableFuture<Integer> listeningPort(){ return listening; }
	
	private final Map<String, StoredSession> storedSessions = new HashMap<>();
	
	private final AtomicLong     modId = new AtomicLong();
	public final  SessionSetView view;
	
	public DBLogIngestServer(UnsafeSupplier<FrameDB, IOException> frameDBInit){ this(frameDBInit, IPC.DEFAULT_PORT); }
	public DBLogIngestServer(UnsafeSupplier<FrameDB, IOException> frameDBInit, int port){
		this.port = port;
		this.frameDBInit = frameDBInit;
		
		view = makeView();
		
		//lazy init db
		Thread.ofVirtual().start(() -> {
			UtilL.sleep(100);
			try{
				getDB();
			}catch(IOException e){
				e.printStackTrace();
			}
		});
	}
	
	public void deleteSession(String name) throws IOException{
		synchronized(storedSessions){
			var stored = storedSessions.get(name);
			if(stored == null) return;
			synchronized(connections){
				for(var connection : connections.values()){
					Session active;
					connection.lock.lock();
					try{ active = connection.sessions.get(name); }finally{ connection.lock.unlock(); }
					if(active != null) active.close();
				}
			}
			stored.frameDB.clear(name);
			stored.refreshFrameCount();
			storedSessions.remove(name, stored);
			modId.incrementAndGet();
		}
	}
	
	private SessionSetView makeView(){
		return new SessionSetView(){
			
			private long seenId;
			@Override
			public boolean canDeleteSessions(){ return true; }
			@Override
			public void deleteSession(String name) throws IOException{ DBLogIngestServer.this.deleteSession(name); }
			
			@Override
			public boolean checkPopDirty(){
				long sid = seenId, actual = modId.get();
				seenId = actual;
				return sid != actual;
			}
			
			@Override
			public Set<String> getSessionNames(){ return listSessionNames(); }
			
			@Override
			public Optional<SessionView> getAnySession(){
				synchronized(storedSessions){
					var name = Iters.keys(storedSessions).findFirst();
					return name.flatMap(this::getSession);
				}
			}
			
			@Override
			public Optional<SessionView> getSession(String name){
				synchronized(storedSessions){
					return Optional.ofNullable(storedSessions.get(name));
				}
			}
			
			@Override
			public String toString(){
				return "IngestDBView" + listSessionNames();
			}
		};
	}
	
	private FrameDB getDB() throws IOException{
		if(db == null) loadDB();
		return db;
	}
	private void loadDB() throws IOException{
		synchronized(this){
			if(db == null){
				var db = frameDBInit.get();
				Objects.requireNonNull(db);
				db.startIdleOptimizer();
				this.db = db;
			}
		}
	}
	
	public void stop(){
		run = false;
		if(serverSocket != null){
			try{
				serverSocket.close();
			}catch(IOException e){
				throw new UncheckedIOException(e);
			}
		}
	}
	
	public void start() throws IOException{
		try(var soc = new ServerSocket(port)){
			this.serverSocket = soc;
			listening.complete(soc.getLocalPort());
			while(run){
				listenForConnection(soc);
			}
		}catch(BindException e){
			listening.completeExceptionally(e);
			throw new IOException("Failed to start listening on port " + port, e);
		}catch(SocketException e){
			if(run) throw e;
		}finally{
			synchronized(connections){
				for(var connection : List.copyOf(connections.values())) connection.close();
			}
			if(db != null) db.close();
		}
	}
	
	private void listenForConnection(ServerSocket soc) throws IOException{
		ServerSocket ss = IPC.receiveHandshake(soc);
		if(ss == null) return;
		
		CompletableFuture.runAsync(() -> {
			try(ss; var managementSocket = ss.accept()){
				
				var con = new Connection(managementSocket);
				synchronized(connections){
					connections.put(ss.getLocalPort(), con);
				}
				
				modId.incrementAndGet();
				while(true){
					var toClose = con.processConnection();
					if(toClose) break;
				}
				
			}catch(Throwable e){
				e.printStackTrace();
			}finally{
				synchronized(connections){
					connections.remove(ss.getLocalPort());
				}
				UtilL.closeSilently(ss);
			}
		}, Thread.ofVirtual()::start);
	}
	
	public Set<String> listSessionNames(){
		synchronized(storedSessions){
			return Set.copyOf(storedSessions.keySet());
		}
	}
	public boolean isSessionActive(String name){
		synchronized(connections){
			for(Connection value : connections.values()){
				if(value.hasSession(name)){
					return true;
				}
			}
			return false;
		}
	}
	
}
