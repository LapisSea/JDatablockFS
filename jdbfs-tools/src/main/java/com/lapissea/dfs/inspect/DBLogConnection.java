package com.lapissea.dfs.inspect;

import com.lapissea.dfs.Utils;
import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.inspect.logging.MemoryLogConfig;
import com.lapissea.dfs.io.IOHook;
import com.lapissea.dfs.io.IOInterface;
import com.lapissea.dfs.logging.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.LongStream;

import static com.lapissea.dfs.inspect.IPC.CLIENT;
import static com.lapissea.dfs.inspect.IPC.writeEnum;

public interface DBLogConnection extends Closeable{
	
	record Snapshot(byte[] data, IPC.RangeSet writes, String stacktrace, long timestampNanos){
		public static Snapshot capture(IOInterface data, LongStream writes) throws IOException{
			long now = System.nanoTime();
			return new Snapshot(data.readAll(), IPC.RangeSet.from(writes), Utils.errToStackTrace(new Throwable("writeEvent")), now);
		}
	}
	
	interface Session extends Closeable{
		
		record SessionStats(long frameCount, long lastFrameUid){ }
		
		IOHook getIOHook();
		default void logSnapshot(Snapshot snapshot) throws IOException{ throw new UnsupportedOperationException(); }
		byte[] readFrame(long uid) throws IOException;
		SessionStats readStats() throws IOException;
		void clear() throws IOException;
		default void delete() throws IOException                      { throw new UnsupportedOperationException(); }
		
		default byte[] readLastFrame() throws IOException{
			var stats = readStats();
			if(stats.frameCount == 0) throw new IOException("No frame found");
			var last = stats.lastFrameUid();
			return readFrame(last);
		}
	}
	
	final class OfRemote implements DBLogConnection{
		
		private final Socket               sessionManagementSocket;
		private final Map<String, Session> sessions = new HashMap<>();
		
		public OfRemote() throws IOException{
			this(new InetSocketAddress(InetAddress.getLoopbackAddress(), MemoryLogConfig.read().negotiationPort()));
		}
		
		public OfRemote(InetSocketAddress serverAddress) throws IOException{
			Objects.requireNonNull(serverAddress);
			
			var handshake = IPC.clientHandshake(serverAddress);
			
			var communicationAddress = new InetSocketAddress(serverAddress.getAddress(), handshake.sessionManagementPort());
			
			sessionManagementSocket = new Socket();
			sessionManagementSocket.connect(communicationAddress);
			CLIENT.trace("Opened session handler on {}#green", communicationAddress);
		}
		
		@Override
		public boolean isOpen(){ return !sessionManagementSocket.isClosed(); }
		private final Lock sessionLock = new ReentrantLock();
		
		@Override
		public void close() throws IOException{
			List<Session> closing;
			sessionLock.lock();
			try{
				if(sessionManagementSocket.isClosed()) return;
				closing = List.copyOf(sessions.values());
				sessions.clear();
			}finally{ sessionLock.unlock(); }
			for(var session : closing) session.close();
			var out = new DataOutputStream(sessionManagementSocket.getOutputStream());
			IPC.writeEnum(out, IPC.MSGConnection.END, true);
			sessionManagementSocket.close();
		}
		
		
		private final class IPCSession implements Session, IOHook{
			
			private final String name;
			private final Socket socket;
			
			private final DataInputStream  socketIn;
			private final DataOutputStream socketOut;
			
			private final Lock ioLock = new ReentrantLock();
			
			private long          uid;
			private IPC.FullFrame last;
			private long          lastWriteNanos;
			
			private IPCSession(String name, Socket socket) throws IOException{
				this.name = name;
				this.socket = Objects.requireNonNull(socket);
				socketOut = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
				socketIn = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
			}
			
			@Override
			public IOHook getIOHook(){ return this; }
			
			@Override
			public byte[] readFrame(long uid) throws IOException{
				ioLock.lock();
				try{
					if(socket.isClosed()){
						throw new IllegalStateException("Session closed");
					}
					
					writeEnum(socketOut, IPC.MSGSession.READ_FULL, false);
					socketOut.writeLong(uid);
					socketOut.flush();
					
					var msg = IPC.readEnum(socketIn, IPC.MSGSession.class);
					switch(msg){
						case FRAME_FULL -> {
							var frame = IPC.readFullFrame(socketIn);
							return frame.data();
						}
						case NACK -> throw new IOException("NACK on readFrame");
						default -> throw new IOException("Unexpected readFrame response: " + msg);
					}
				}finally{
					ioLock.unlock();
				}
			}
			
			@Override
			public SessionStats readStats() throws IOException{
				ioLock.lock();
				try{
					writeEnum(socketOut, IPC.MSGSession.READ_STATS, true);
					requireAckResponse("readStats");
					return IPC.readStats(socketIn);
				}finally{
					ioLock.unlock();
				}
			}
			
			@Override
			public void clear() throws IOException{
				ioLock.lock();
				try{
					writeEnum(socketOut, IPC.MSGSession.CLEAR, true);
					requireAckResponse("clear");
					last = null;
					uid = 0;
				}finally{
					ioLock.unlock();
				}
			}
			
			@Override
			public void delete() throws IOException{
				ioLock.lock();
				try{
					if(socket.isClosed()) return;
					writeEnum(socketOut, IPC.MSGSession.DELETE, true);
					requireAckResponse("delete");
					socket.close();
				}finally{ ioLock.unlock(); }
				sessionLock.lock();
				try{ sessions.remove(name, this); }finally{ sessionLock.unlock(); }
			}
			
			@Override
			public void close() throws IOException{
				ioLock.lock();
				try{
					if(socket.isClosed()) return;
					CLIENT.trace("Closing log session {}#yellow", name);
					sessionLock.lock();
					try{
						sessions.remove(name, this);
					}finally{
						sessionLock.unlock();
					}
					try{ writeEnum(socketOut, IPC.MSGSession.END, true); }catch(
						                                                      SocketException ignored){ /* The server may already have deleted the session. */ }
					socket.close();
				}finally{
					ioLock.unlock();
				}
			}
			
			@Override
			public void writeEvent(IOInterface data, LongStream writeIds) throws IOException{ logSnapshot(Snapshot.capture(data, writeIds)); }
			@Override
			public void logSnapshot(Snapshot snapshot) throws IOException{
				if(socket.isClosed()){
					return;
				}
				
				ioLock.lock();
				try{
					if(socket.isClosed()){
						return;
					}
					
					long now                = snapshot.timestampNanos();
					long writeIntervalNanos = last == null? -1 : Math.max(0, now - lastWriteNanos);
					var  stacktrace         = snapshot.stacktrace();
					var  bytes              = snapshot.data();
					var  writeSet           = snapshot.writes();
					var  uid                = ++this.uid;
					
					var full = new IPC.FullFrame(uid, bytes, writeSet, stacktrace, writeIntervalNanos);
					if(last != null){
						var diff = FrameUtils.computeDiff(last.data(), bytes);
						
						if(FrameUtils.preferDiff(diff.blocks(), bytes.length)){
							IPC.writeEnum(socketOut, IPC.MSGSession.FRAME_DIFF, false);
							IPC.writeDiffFrame(socketOut, new IPC.DiffFrame(uid, last.uid(), diff.newSize().orElse(-1), diff.blocks(), writeSet, stacktrace, writeIntervalNanos));
						}else{
							IPC.writeEnum(socketOut, IPC.MSGSession.FRAME_FULL, false);
							IPC.writeFullFrame(socketOut, full);
						}
					}else{
						IPC.writeEnum(socketOut, IPC.MSGSession.FRAME_FULL, false);
						IPC.writeFullFrame(socketOut, full);
					}
					last = full;
					lastWriteNanos = now;
					
					socketOut.flush();
					try{
						requireAckResponse("writeEvent");
					}catch(IOException e){
						socket.close();
						Log.warn("Failed to send frame because: {}#red", e);
					}
					CLIENT.trace("[{}#green] frame {}#green acknowledged", name, uid);
				}finally{
					ioLock.unlock();
				}
			}
			
			private void requireAckResponse(String actionName) throws IOException{
				var response = IPC.readEnum(socketIn, IPC.MSGSession.class);
				switch(response){
					case ACK -> { }//ok
					case NACK -> throw new IOException("Got NACK on " + actionName);
					default -> throw new IOException("Unexpected " + actionName + " response: " + response);
				}
			}
			
			@Override
			public String toString(){
				return "RemoteSession{" + name + "}";
			}
		}
		
		@Override
		public Session openSession(String name){
			sessionLock.lock();
			try{
				if(sessionManagementSocket.isClosed()){
					throw new IllegalStateException("Connection is closed");
				}
				var existing = sessions.get(name);
				if(existing instanceof IPCSession remote && remote.socket.isClosed()){
					sessions.remove(name);
					existing = null;
				}
				if(existing != null){
					return existing;
				}
				
				CLIENT.trace("Requesting session {}#yellow", name);
				var sessionSocket = IPC.requestSession(sessionManagementSocket, name);
				CLIENT.info("Opened session {}#green on port: {}#green", name, sessionSocket.getPort());
				
				var ses = new IPCSession(name, sessionSocket);
				ses.clear();
				sessions.put(name, ses);
				return ses;
			}catch(IOException e){
				throw new RuntimeException("Failed to create session", e);
			}finally{
				sessionLock.unlock();
			}
		}
	}
	
	final class Blank implements DBLogConnection{
		public static final DBLogConnection INSTANCE = new Blank();
		private Blank(){ }
		@Override
		public boolean isOpen(){ return false; }
		@Override
		public Session openSession(String name){ return BlankSession.INSTANCE; }
		@Override
		public void close(){ }
		
		private static final class BlankSession implements Session{
			static final Session INSTANCE = new BlankSession();
			private BlankSession(){ }
			@Override
			public IOHook getIOHook(){ return (data, writes) -> { }; }
			@Override
			public byte[] readFrame(long uid){ return new byte[0]; }
			@Override
			public SessionStats readStats(){ return new SessionStats(0, -1); }
			@Override
			public void clear(){ }
			@Override
			public void close(){ }
			@Override
			public void delete(){ }
		}
	}
	
	default boolean isOpen(){ return true; }
	Session openSession(String name);
	
}
