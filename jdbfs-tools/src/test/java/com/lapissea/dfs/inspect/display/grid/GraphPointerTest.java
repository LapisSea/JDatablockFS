package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.graph.ObjectGraph;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.tools.DrawFont;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertTrue;

public class GraphPointerTest{
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c)                               { return true; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};

	@Test
	public void everyBucketPointerIsFoundEvenPastTheFirstChunk() throws Exception{
		var cluster = Cluster.emptyMem();
		// Map buckets are a list of node references that keeps growing, so it continues into further chunks.
		IOMap<Integer, Integer> map = cluster.roots().request("map", IOMap.class, Integer.class, Integer.class);
		for(int i = 0; i<40; i++) map.put(i, i);

		// A view, since the graph and the scene each open the same frame.
		var frame = new SessionSetView.FrameData(MemoryData.viewOf(cluster.getSource().readAll()), IPC.RangeSet.EMPTY, "");
		var graph = new ObjectGraph();
		graph.setFrameData(frame);
		graph.advance(true, new ObjectGraph.View(800, 600, -1000, -1000, false, false), 1F/60);

		var grid  = new GridUtils.ByteGridSize(32, 20, new Extent2D(640, 4000));
		var scene = new GridScene(new MultiRendererBuffer.TokenBuilder(FONT, grid), frame, grid);
		scene.build();

		var edges = new ArrayList<ObjectGraph.Bubble>();
		collect(graph.root(), edges);
		assertTrue(edges.size()>=40, "Graph has the bucket nodes, found " + edges.size());

		var missing  = new ArrayList<String>();
		var inexact  = new ArrayList<String>();
		var unknown  = new ArrayList<String>();
		var outside  = new ArrayList<String>();
		for(var child : edges){
			var parentKey = new GridScene.StructKey(child.parent().address(), child.parent().offset());
			var childKey  = new GridScene.StructKey(child.address(), child.offset());
			var target    = new MultiRendererBuffer.TokenBuilder(FONT);
			scene.renderGraphPointer(target, parentKey, childKey, 1);
			var name = child.name() + " @" + childKey;
			if(target.tokenCount() == 0) missing.add(name);
			// Matched by the exact reference, not by falling back to chunk addresses.
			if(scene.pointersTo(childKey).isEmpty()) inexact.add(name);
			if(!scene.hasStruct(childKey)) unknown.add(name);
			// The highlighted arrow has to end inside the highlighted outline of the object it points at.
			var ranges = scene.structRanges(childKey);
			for(var ptr : scene.pointersTo(childKey)){
				if(ranges.stream().noneMatch(r -> ptr.to()>=r.from() && ptr.to()<r.to())) outside.add(name + " -> " + ptr.to() + " not in " + ranges);
			}
		}
		assertTrue(outside.isEmpty(), "Arrows end outside their object: " + outside);
		assertTrue(missing.isEmpty(), "No highlighted pointer for: " + missing);
		assertTrue(inexact.isEmpty(), "Not matched by reference: " + inexact);
		assertTrue(unknown.isEmpty(), "No struct outline for: " + unknown);
		assertTrue(scene.hasStruct(new GridScene.StructKey(graph.root().address(), graph.root().offset())), "Root struct is known");
	}

	@Test
	public void hoveringAnObjectFindsThePointersToIt() throws Exception{
		var cluster = Cluster.emptyMem();
		IOMap<Integer, Integer> map = cluster.roots().request("map", IOMap.class, Integer.class, Integer.class);
		for(int i = 0; i<40; i++) map.put(i, i);
		var frame = new SessionSetView.FrameData(MemoryData.viewOf(cluster.getSource().readAll()), IPC.RangeSet.EMPTY, "");
		var graph = new ObjectGraph();
		graph.setFrameData(frame);
		graph.advance(true, new ObjectGraph.View(800, 600, -1000, -1000, false, false), 1F/60);
		var grid  = new GridUtils.ByteGridSize(32, 20, new Extent2D(640, 4000));
		var scene = new GridScene(new MultiRendererBuffer.TokenBuilder(FONT, grid), frame, grid);
		scene.build();
		
		var edges = new ArrayList<ObjectGraph.Bubble>();
		collect(graph.root(), edges);
		var missing = new ArrayList<String>();
		for(var child : edges){
			var key    = new GridScene.StructKey(child.address(), child.offset());
			var ranges = scene.structRanges(key);
			var last   = ranges.getLast();
			// Any byte of the object works, including one in a later chunk.
			for(long at : new long[]{ranges.getFirst().from(), last.to() - 1}){
				if(!scene.incomingPointers(at).containsAll(scene.pointersTo(key))) missing.add(child.name() + " @" + at);
			}
		}
		assertTrue(missing.isEmpty(), "Hover did not find the incoming pointers for: " + missing);
		assertTrue(scene.incomingPointers(0).isEmpty(), "The magic ID is not referenced");
	}
	
	private static void collect(ObjectGraph.Bubble node, List<ObjectGraph.Bubble> dest){
		for(var child : node.children()){
			// Only edges into another chunk are pointers in the grid.
			if(child.address() != 0 && child.address() != node.address()) dest.add(child);
			collect(child, dest);
		}
	}
}
