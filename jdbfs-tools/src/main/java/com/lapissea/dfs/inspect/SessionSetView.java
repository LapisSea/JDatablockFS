package com.lapissea.dfs.inspect;

import com.lapissea.dfs.io.IOInterface;
import com.lapissea.dfs.io.impl.MemoryData;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

public abstract class SessionSetView{
	
	public static class Lazy extends SessionSetView{
		
		private SessionSetView data;
		private boolean        dirty;
		
		public synchronized void init(SessionSetView data){
			Objects.requireNonNull(data);
			if(this.data != null) throw new IllegalStateException();
			this.data = data;
			dirty = true;
		}
		
		@Override
		public Optional<SessionView> getSession(String name){
			if(data == null) return Optional.empty();
			return data.getSession(name);
		}
		
		@Override
		public Optional<SessionView> getAnySession(){
			if(data == null) return Optional.empty();
			return data.getAnySession();
		}
		
		@Override
		public boolean checkPopDirty(){
			var d = dirty;
			if(data == null || d){
				dirty = false;
				return d;
			}
			return data.checkPopDirty();
		}
		@Override
		public Set<String> getSessionNames(){
			if(data == null) return Set.of();
			return data.getSessionNames();
		}
		
		@Override
		public boolean canDeleteSessions(){
			return data != null && data.canDeleteSessions();
		}
		@Override
		public void deleteSession(String name) throws IOException{
			if(data != null){
				data.deleteSession(name);
			}
		}
		@Override
		public String toString(){
			return data == null? "Lazy<Uninitialized>" : data.toString();
		}
	}
	
	public static final class Combined extends SessionSetView{
		
		private final List<SessionSetView> views;
		
		public Combined(SessionSetView... views){
			this.views = List.of(views);
		}
		
		@Override
		public boolean checkPopDirty(){
			boolean dirty = false;
			for(var view : views){
				dirty |= view.checkPopDirty();
			}
			return dirty;
		}
		
		@Override
		public Set<String> getSessionNames(){
			var names = new TreeSet<String>();
			for(var view : views) names.addAll(view.getSessionNames());
			return Set.copyOf(names);
		}
		
		@Override
		public Optional<SessionView> getSession(String name){
			for(var view : views){
				var session = view.getSession(name);
				if(session.isPresent()) return session;
			}
			return Optional.empty();
		}
		
		@Override
		public Optional<SessionView> getAnySession(){
			return getSessionNames().stream().sorted().findFirst().flatMap(this::getSession);
		}
		@Override
		public boolean canDeleteSessions(){
			return views.stream().anyMatch(SessionSetView::canDeleteSessions);
		}
		@Override
		public void deleteSession(String name) throws IOException{
			for(var view : views)
				if(view.getSession(name).isPresent()){
					view.deleteSession(name);
					return;
				}
		}
	}
	
	public static class Empty extends SessionSetView{
		@Override
		public Optional<SessionView> getSession(String name){ return Optional.empty(); }
		@Override
		public Optional<SessionView> getAnySession(){ return Optional.empty(); }
		@Override
		public boolean checkPopDirty(){ return false; }
		@Override
		public Set<String> getSessionNames(){ return Set.of(); }
		@Override
		public String toString(){ return "EmptySessionSet"; }
	}
	
	public record FrameData(IOInterface contents, IPC.RangeSet writes, String stacktrace, long writeIntervalNanos, Runnable presentation){
		public FrameData(IOInterface contents, IPC.RangeSet writes, String stacktrace, long writeIntervalNanos){
			this(contents, writes, stacktrace, writeIntervalNanos, () -> { });
		}
		public void framePresented(){
			presentation.run();
		}
		public FrameData(IOInterface contents, IPC.RangeSet writes, String stacktrace){
			this(contents, writes, stacktrace, -1);
		}
		public static final FrameData EMPTY = new SessionSetView.FrameData(MemoryData.viewOf(new byte[0]), IPC.RangeSet.EMPTY, "");
	}
	
	public interface SessionView{
		String name();
		int frameCount();
		FrameData getFrameData(int id);
		default long dependenciesVersion(){ return 0; }
		default Optional<FrameDB.OptimizationStatus> optimizationStatus(){
			return Optional.empty();
		}
		default Optional<FrameDependencies.Reconstruction> measureReconstruction(int index) throws IOException{
			return Optional.empty();
		}
		default Optional<List<FrameDependencies.Frame>> dependencies() throws IOException{
			return Optional.empty();
		}
	}
	
	public boolean canDeleteSessions()                       { return false; }
	public void deleteSession(String name) throws IOException{ throw new UnsupportedOperationException("Session deletion unavailable"); }
	
	public abstract boolean checkPopDirty();
	
	public abstract Set<String> getSessionNames();
	
	public abstract Optional<SessionView> getAnySession();
	public abstract Optional<SessionView> getSession(String name);
	
}
