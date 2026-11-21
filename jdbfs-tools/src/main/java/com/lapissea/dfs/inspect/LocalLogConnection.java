package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.io.IOHook;
import com.lapissea.dfs.io.IOInterface;
import com.lapissea.dfs.io.impl.FileRandomAccessData;
import com.lapissea.dfs.io.impl.MemoryData;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;

/**
 * In process connection to log file
 */
public final class LocalLogConnection implements DBLogConnection{
	private final    Path                      path;
	private final    FileRandomAccessData      storage;
	private final    FrameDB                   db;
	private final    Map<String, LocalSession> sessions     = new LinkedHashMap<>();
	private volatile Map<String, LocalSession> viewSessions = Collections.emptyMap();
	private final    AtomicBoolean             dirty        = new AtomicBoolean();
	private final    boolean                   awaitDisplay;
	private          boolean                   closed;
	
	public LocalLogConnection(boolean awaitDisplay) throws IOException{
		this.awaitDisplay = awaitDisplay;
		path = Files.createTempFile("jdbfs-capture-", ".db");
		
		storage = new FileRandomAccessData(path.toFile());
		db = new FrameDB(storage);
		
		db.startIdleOptimizer();
	}
	
	public final SessionSetView view = new SessionSetView(){
		@Override
		public boolean checkPopDirty(){ return dirty.getAndSet(false); }
		@Override
		public Set<String> getSessionNames(){ return Set.copyOf(viewSessions.keySet()); }
		@Override
		public Optional<SessionView> getAnySession(){ return viewSessions.values().stream().findFirst().map(s -> s); }
		@Override
		public Optional<SessionView> getSession(String name){ return Optional.ofNullable(viewSessions.get(name)); }
		@Override
		public boolean canDeleteSessions(){ return true; }
		@Override
		public void deleteSession(String name) throws IOException{ LocalLogConnection.this.delete(name); }
	};
	
	private void publishSessions(){ viewSessions = Collections.unmodifiableMap(new LinkedHashMap<>(sessions)); }
	
	@Override
	public synchronized boolean isOpen(){ return !closed; }
	@Override
	public synchronized Session openSession(String name){
		if(closed) throw new IllegalStateException("Connection closed");
		var current = sessions.get(name);
		if(current == null || current.finished){
			
			try{
				db.clear(name);
			}catch(IOException e){
				throw new UncheckedIOException(e);
			}
			
			current = new LocalSession(name);
			
			sessions.put(name, current);
			dirty.set(true);
			
			publishSessions();
		}
		return current;
	}
	private synchronized void delete(String name) throws IOException{
		var session = sessions.remove(name);
		if(session == null) return;
		
		session.finished = true;
		session.lastSnapshot = null;
		session.frameCountV = 0;
		
		db.clear(name);
		dirty.set(true);
		
		publishSessions();
		notifyAll();
	}
	@Override
	public synchronized void close() throws IOException{
		if(closed) return;
		closed = true;
		
		for(var session : sessions.values()){
			session.lastSnapshot = null;
		}
		
		notifyAll();
		db.close();
		Files.deleteIfExists(path);
	}
	
	private final class LocalSession implements Session, SessionSetView.SessionView, IOHook{
		
		private final String name;
		private       long   uid, lastWriteNanos, presented, generation;
		private volatile int     frameCountV;
		private          boolean finished;
		private          byte[]  lastSnapshot;
		
		LocalSession(String name){ this.name = name; }
		@Override
		public String name(){ return name; }
		@Override
		public long dependenciesVersion(){ return db.dependenciesVersion(); }
		@Override
		public Optional<FrameDB.OptimizationStatus> optimizationStatus(){ return Optional.of(db.optimizationStatus()); }
		@Override
		public Optional<FrameDependencies.Reconstruction> measureReconstruction(int index) throws IOException{
			synchronized(LocalLogConnection.this){
				return Optional.of(db.measureReconstruction(name, index));
			}
		}
		@Override
		public Optional<List<FrameDependencies.Frame>> dependencies() throws IOException{
			synchronized(LocalLogConnection.this){
				return Optional.of(db.dependencies(name));
			}
		}
		@Override
		public IOHook getIOHook(){ return this; }
		@Override
		public byte[] readFrame(long id) throws IOException{
			synchronized(LocalLogConnection.this){
				var f = db.resolve(name, id);
				if(f == null) throw new IOException("Frame not found: " + id);
				return f.data();
			}
		}
		
		@Override
		public SessionStats readStats() throws IOException{
			synchronized(LocalLogConnection.this){
				return db.sequenceInfo(name);
			}
		}
		
		@Override
		public int frameCount(){ return frameCountV; }
		
		@Override
		public SessionSetView.FrameData getFrameData(int id){
			try{
				synchronized(LocalLogConnection.this){
					var f = db.resolveIndex(name, id);
					if(f == null) return SessionSetView.FrameData.EMPTY;
					long epoch = generation;
					
					return new SessionSetView.FrameData(MemoryData.viewOf(f.data()), f.writes(), f.stacktrace(), f.writeIntervalNanos(), () -> {
						synchronized(LocalLogConnection.this){
							if(sessions.get(name) == this && epoch == generation){
								presented = Math.max(presented, f.uid());
								LocalLogConnection.this.notifyAll();
							}
						}
					});
				}
			}catch(IOException e){
				throw new UncheckedIOException(e);
			}
		}
		@Override
		public void clear() throws IOException{
			synchronized(LocalLogConnection.this){
				db.clear(name);
				generation++;
				lastSnapshot = null;
				uid = presented = lastWriteNanos = 0;
				frameCountV = 0;
				dirty.set(true);
				LocalLogConnection.this.notifyAll();
			}
		}
		@Override
		public void delete() throws IOException{ LocalLogConnection.this.delete(name); }
		@Override
		public void close(){
			synchronized(LocalLogConnection.this){
				finished = true;
				lastSnapshot = null;
				LocalLogConnection.this.notifyAll();
			}
		}
		@Override
		public void writeEvent(IOInterface data, LongStream writes) throws IOException{ logSnapshot(DBLogConnection.Snapshot.capture(data, writes)); }
		@Override
		public void logSnapshot(DBLogConnection.Snapshot snapshot) throws IOException{
			long frame;
			synchronized(LocalLogConnection.this){
				if(closed || finished) return;
				long now = snapshot.timestampNanos();
				frame = ++uid;
				long          interval = frame == 1? -1 : Math.max(0, now - lastWriteNanos);
				IPC.SendFrame stored   = new IPC.FullFrame(frame, snapshot.data(), snapshot.writes(), snapshot.stacktrace(), interval);
				if(lastSnapshot != null){
					var diff = FrameUtils.computeDiff(lastSnapshot, snapshot.data());
					if(FrameUtils.preferDiff(diff.blocks(), snapshot.data().length)){
						stored = new IPC.DiffFrame(frame, frame - 1, diff.newSize().orElse(-1), diff.blocks(), snapshot.writes(), snapshot.stacktrace(), interval);
					}
				}
				
				db.store(name, stored);
				
				lastSnapshot = snapshot.data();
				lastWriteNanos = now;
				frameCountV = Math.toIntExact(frame);
				dirty.set(true);
				
				long epoch = generation;
				while(awaitDisplay && !closed && !finished && epoch == generation && presented<frame){
					try{
						LocalLogConnection.this.wait();
					}catch(InterruptedException e){
						Thread.currentThread().interrupt();
						throw new IOException("Interrupted waiting for display", e);
					}
				}
			}
		}
	}
}
