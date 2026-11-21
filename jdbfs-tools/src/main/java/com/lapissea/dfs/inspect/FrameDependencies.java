package com.lapissea.dfs.inspect;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class FrameDependencies{
	public record Frame(int index, long uid, Long previousUid, long storedBytes, int parts, int newSize){
		public boolean full(){ return previousUid == null; }
	}
	
	public record Row(Frame frame, int depth, boolean children, String problem, long patchBytes, long patchParts, long readBytes){ }
	
	public record Reconstruction(long uid, int bytes, long nanos){ }
	
	public record Layout(List<Row> rows, int fullCount, int diffCount, long storedBytes, int maxDepth){ }
	
	private record Pending(Frame frame, int depth, String problem, long patchBytes, long patchParts, long readBytes){
		Pending(Frame frame, int depth, String problem){ this(frame, depth, problem, 0, 0, 0); }
	}
	
	public static Layout layout(List<Frame> frames){
		var byId     = new LinkedHashMap<Long, Frame>();
		var children = new HashMap<Long, List<Frame>>();
		
		for(var frame : frames){
			byId.put(frame.uid(), frame);
		}
		
		for(var frame : frames){
			if(!frame.full()){
				children.computeIfAbsent(frame.previousUid(), ignored -> new ArrayList<>()).add(frame);
			}
		}
		
		var roots = new ArrayList<Pending>();
		for(var frame : frames){
			if(frame.full()){
				roots.add(new Pending(frame, 0, ""));
			}else if(!byId.containsKey(frame.previousUid())){
				roots.add(new Pending(frame, 0, "Missing base " + frame.previousUid()));
			}
		}
		
		var rows    = new ArrayList<Row>();
		var visited = new HashSet<Long>();
		
		for(var root : roots){
			append(root, children, visited, rows);
		}
		for(var frame : frames){
			if(!visited.contains(frame.uid())){
				append(new Pending(frame, 0, "Cycle: no full base"), children, visited, rows);
			}
		}
		
		int  full  = 0, depth = 0;
		long bytes = 0;
		for(var row : rows){
			if(row.frame().full()) full++;
			bytes += row.frame().storedBytes();
			depth = Math.max(depth, row.depth());
		}
		
		return new Layout(List.copyOf(rows), full, rows.size() - full, bytes, depth);
	}
	
	private static void append(Pending root, Map<Long, List<Frame>> children, Set<Long> visited, List<Row> rows){
		var pending = new ArrayDeque<Pending>();
		pending.push(root);
		
		while(!pending.isEmpty()){
			var current = pending.pop();
			if(!visited.add(current.frame().uid())){
				continue;
			}
			
			var  next       = children.getOrDefault(current.frame().uid(), List.of());
			long patchBytes = current.patchBytes() + (current.frame().full()? 0 : current.frame().storedBytes());
			long patchParts = current.patchParts() + current.frame().parts();
			long readBytes  = current.readBytes() + current.frame().storedBytes();
			
			rows.add(new Row(current.frame(), current.depth(), !next.isEmpty(), current.problem(), patchBytes, patchParts, readBytes));
			for(int i = next.size() - 1; i>=0; i--){
				pending.push(new Pending(next.get(i), current.depth() + 1, current.problem(), patchBytes, patchParts, readBytes));
			}
		}
	}
}
