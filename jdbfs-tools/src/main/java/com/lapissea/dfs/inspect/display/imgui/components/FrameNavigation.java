package com.lapissea.dfs.inspect.display.imgui.components;

import java.util.HashMap;
import java.util.Map;

public final class FrameNavigation{
	
	public static final class State{
		public int frame = 1, start = -1, end = -1;
		public boolean follow = true;
		
		public int first(int count){ return count == 0? 0 : Math.clamp(start<0? 1 : start, 1, count); }
		public int last(int count) { return count == 0? 0 : Math.clamp(end<0? count : end, first(count), count); }
		public void clamp(int count){
			if(count == 0){
				frame = 0;
				return;
			}
			
			if(start != -1) start = first(count);
			if(end != -1) end = last(count);
			
			frame = follow? last(count) : Math.clamp(frame, first(count), last(count));
		}
		
		public void seek(int target, int count){
			frame = count == 0? 0 : Math.clamp(target, first(count), last(count));
			follow = count>0 && frame == count;
		}
		
		public void step(int delta, int count){ seek(frame + delta, count); }
	}
	
	private final Map<String, State> sessions = new HashMap<>();
	
	public State session(String name){
		return sessions.computeIfAbsent(name, ignored -> new State());
	}
	public void delete(String name){
		sessions.remove(name);
	}
	public static int scrub(float relative, int first, int last){
		return first + Math.round(Math.clamp(relative, 0, 1)*(last - first));
	}
}
