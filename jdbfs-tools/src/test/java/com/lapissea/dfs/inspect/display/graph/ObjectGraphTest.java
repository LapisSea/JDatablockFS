package com.lapissea.dfs.inspect.display.graph;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.collections.IOList;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.annotations.IOValue;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.*;

public class ObjectGraphTest{
	private static final ObjectGraph.View VIEW = new ObjectGraph.View(800, 600, -1000, -1000, false, false);
	
	@IOValue
	public static class Child extends IOInstance.Managed<Child>{
		public int value;
		public Child()         { }
		public Child(int value){ this.value = value; }
	}
	
	@IOValue
	public static class Holder extends IOInstance.Managed<Holder>{
		@IOValue.Reference public Child child;
		public Holder()         { }
		public Holder(int value){ child = new Child(value); }
	}
	
	private static SessionSetView.FrameData frame(int value) throws Exception{
		var            cluster = Cluster.emptyMem();
		IOList<Holder> list    = cluster.roots().request("graph", IOList.class, Holder.class);
		var            holder  = new Holder(value);
		// Establish the reference before the list computes its serialized size.
		try(var allocation = AllocateTicket.bytes(128).submitAsTempMem(cluster)){
			try(var io = allocation.chunk().io()){ StandardStructPipe.of(Holder.class).write(cluster, io, holder); }
			list.add(holder);
		}
		return new SessionSetView.FrameData(MemoryData.viewOf(cluster.getSource().readAll()), IPC.RangeSet.EMPTY, "");
	}
	private static SessionSetView.FrameData invalid(){
		return new SessionSetView.FrameData(MemoryData.viewOf(new byte[]{1, 2, 3}), IPC.RangeSet.EMPTY, "invalid");
	}
	
	@Test
	public void resizingScalesTheLayoutInsteadOfClampingIt() throws Exception{
		var graph = new ObjectGraph();
		graph.setFrameData(frame(17));
		for(int i = 0; i<200; i++) graph.advance(true, VIEW, 1F/60);
		var before = new ArrayList<double[]>();
		collect(graph.root(), b -> before.add(new double[]{b.x()/VIEW.width(), b.y()/VIEW.height()}));
		
		var small = new ObjectGraph.View(400, 300, -1000, -1000, false, false);
		// No time passes, so relaxation can not move anything and only the rescale is measured.
		graph.advance(true, small, 0);
		var after = new ArrayList<double[]>();
		collect(graph.root(), b -> after.add(new double[]{b.x()/small.width(), b.y()/small.height()}));
		
		assertEquals(after.size(), before.size());
		for(int i = 0; i<before.size(); i++){
			assertEquals(after.get(i)[0], before.get(i)[0], 0.05, "Node " + i + " keeps its relative x");
			assertEquals(after.get(i)[1], before.get(i)[1], 0.05, "Node " + i + " keeps its relative y");
		}
	}
	@Test
	public void resetRebuildsTheTreeOneNodeAtATime() throws Exception{
		var graph = new ObjectGraph();
		graph.setFrameData(frame(17));
		for(int i = 0; i<50; i++) graph.advance(true, VIEW, 1F/60);
		int total = graph.nodeCount();
		assertTrue(total>2);
		
		graph.resetLayout();
		assertTrue(graph.rebuilding());
		assertEquals(placed(graph), 1, "Only the root stays");
		
		int previous = 1, frames = 0;
		while(graph.rebuilding()){
			graph.advance(true, VIEW, 1F/60);
			int now = placed(graph);
			assertTrue(now>=previous && now - previous<=1, "Small trees gain at most one node per frame");
			previous = now;
			assertTrue(++frames<1000, "Rebuild finishes");
		}
		assertEquals(placed(graph), total);
		collect(graph.root(), b -> {
			assertTrue(Double.isFinite(b.x()) && Double.isFinite(b.y()));
			assertTrue(b.x()>=0 && b.x()<=VIEW.width() && b.y()>=0 && b.y()<=VIEW.height(), "Inside the view");
			if(b.parent() != null){
				assertTrue(Math.hypot(b.x() - b.parent().x(), b.y() - b.parent().y())<VIEW.width(), "Children start near their parent");
			}
		});
	}
	@Test
	public void frozenLayoutStaysPutUntilTheTreeChanges() throws Exception{
		var graph = new ObjectGraph();
		graph.setFrameData(frame(17));
		graph.advance(true, VIEW, 1F/60);
		graph.resetLayout();
		graph.advance(true, VIEW, 1F/60);
		graph.setFrozen(true);
		var  before = positions(graph.root());
		long steps  = graph.relaxationSteps();
		for(int i = 0; i<30; i++) graph.advance(true, VIEW, 1F/60);
		assertEquals(positions(graph.root()), before, "Nothing moves while frozen, even mid rebuild");
		assertEquals(graph.relaxationSteps(), steps);
		
		graph.setFrameData(frame(18));
		graph.advance(true, VIEW, 1F/60);
		assertFalse(graph.frozen(), "A new frame unfreezes");
		assertTrue(graph.relaxationSteps()>steps);
		
		graph.setFrozen(true);
		graph.resetLayout();
		assertFalse(graph.frozen(), "Resetting the layout unfreezes");
	}
	
	private static int placed(ObjectGraph graph){
		int[] count = {0};
		collect(graph.root(), b -> { if(b.placed()) count[0]++; });
		return count[0];
	}
	
	private static void collect(ObjectGraph.Bubble bubble, java.util.function.Consumer<ObjectGraph.Bubble> action){
		action.accept(bubble);
		for(var child : bubble.children()) collect(child, action);
	}
	
	@Test
	public void hiddenDoesNotReadFramesOrRelaxAndReopensAtLatestFrame() throws Exception{
		var graph = new ObjectGraph();
		graph.setFrameData(invalid());
		for(int i = 0; i<10; i++) graph.advance(false, VIEW, 1);
		assertEquals(graph.processedFrames(), 0L);
		assertEquals(graph.relaxationSteps(), 0L);
		assertNull(graph.error());
		graph.setFrameData(frame(17));
		graph.advance(true, VIEW, 1F/60);
		assertNull(graph.error());
		assertEquals(graph.processedFrames(), 1L);
		assertTrue(graph.nodeCount()>1);
		var  before = positions(graph.root());
		long steps  = graph.relaxationSteps();
		graph.setFrameData(invalid());
		graph.setFrameData(frame(42));
		for(int i = 0; i<10; i++) graph.advance(false, VIEW, 1);
		assertEquals(positions(graph.root()), before);
		assertEquals(graph.relaxationSteps(), steps);
		assertEquals(graph.processedFrames(), 1L);
		graph.advance(true, VIEW, 1F/60);
		assertNull(graph.error());
		assertEquals(graph.processedFrames(), 2L);
	}
	
	@Test
	public void repeatedFrameKeepsNodesAndLayoutWhileNewFramesReuseReferences() throws Exception{
		var graph = new ObjectGraph();
		var first = frame(1);
		graph.setFrameData(first);
		graph.advance(true, VIEW, 1F/60);
		assertNull(graph.error());
		var nodes = nodes(graph.root());
		assertTrue(nodes.stream().anyMatch(n -> n.name().endsWith("child")), "Referenced field appears as a node");
		assertTrue(nodes.stream().anyMatch(n -> n.size()>0 && n.address()>0));
		for(int i = 0; i<20; i++) graph.advance(true, VIEW, 1F/60);
		assertEquals(graph.processedFrames(), 1L);
		assertEquals(nodes(graph.root()), nodes);
		assertTrue(nodes.stream().allMatch(n -> Double.isFinite(n.x()) && Double.isFinite(n.y())));
		graph.setFrameData(frame(2));
		graph.advance(true, VIEW, 1F/60);
		assertNull(graph.error());
		assertEquals(nodes(graph.root()), nodes);
	}
	
	@Test
	public void removedNodesFadeOnlyWhileVisibleAndCanBeResurrected() throws Exception{
		var graph = new ObjectGraph();
		var data  = frame(1);
		graph.setFrameData(data);
		for(int i = 0; i<30; i++) graph.advance(true, VIEW, 1F/60);
		var firstChild = graph.root().children().getFirst();
		graph.setFrameData(SessionSetView.FrameData.EMPTY);
		graph.advance(true, VIEW, 1F/60);
		assertTrue(graph.root().children().isEmpty());
		assertFalse(graph.retiring().isEmpty());
		float age = firstChild.age();
		for(int i = 0; i<100; i++) graph.advance(false, VIEW, 1F/60);
		assertEquals(firstChild.age(), age);
		graph.setFrameData(data);
		graph.advance(true, VIEW, 1F/60);
		assertSame(graph.root().children().getFirst(), firstChild);
	}
	
	@Test
	public void invalidFrameReportsErrorWithoutStoppingFutureFrames() throws Exception{
		var graph = new ObjectGraph();
		graph.setFrameData(invalid());
		graph.advance(true, VIEW, 1F/60);
		assertNotNull(graph.error());
		graph.setFrameData(frame(1));
		graph.advance(true, VIEW, 1F/60);
		assertNull(graph.error());
		assertTrue(graph.nodeCount()>1);
	}
	
	@Test
	public void nearConvergenceAcceleratesThenStopsUntilInvalidated() throws Exception{
		var graph = new ObjectGraph();
		graph.setFrameData(frame(1));
		boolean accelerated = false;
		for(int i = 0; i<2000 && !graph.settled(); i++){
			long before = graph.relaxationSteps();
			graph.advance(true, VIEW, 1F/60);
			accelerated |= graph.relaxationSteps() - before>4;
		}
		assertTrue(accelerated, "Nearly converged layout runs extra steps without waiting for another frame");
		assertTrue(graph.settled());
		long steps  = graph.relaxationSteps();
		var  before = positions(graph.root());
		for(int i = 0; i<20; i++) graph.advance(true, VIEW, 1F/60);
		assertEquals(graph.relaxationSteps(), steps);
		assertEquals(positions(graph.root()), before);
		graph.resetLayout();
		graph.advance(true, VIEW, 1F/60);
		assertTrue(graph.relaxationSteps()>steps);
		steps = graph.relaxationSteps();
		graph.advance(true, new ObjectGraph.View(1000, 700, -1000, -1000, false, false), 1F/60);
		assertTrue(graph.relaxationSteps()>steps);
	}
	
	@Test
	public void draggingKeepsTheSameNodeAcrossFastMotionUntilReleased() throws Exception{
		var graph = new ObjectGraph();
		graph.setFrameData(frame(1));
		graph.advance(true, VIEW, 1F/60);
		var node = graph.root().children().getFirst();
		graph.advance(true, new ObjectGraph.View(800, 600, node.x(), node.y(), true, false), 1F/60);
		assertSame(graph.dragged(), node);
		for(var point : new double[][]{{700, 50}, {20, 550}, {950, -50}}){
			graph.advance(true, new ObjectGraph.View(800, 600, point[0], point[1], true, false), 1F/60);
			assertSame(graph.dragged(), node);
			assertEquals(node.x(), point[0]);
			assertEquals(node.y(), point[1]);
		}
		graph.advance(true, new ObjectGraph.View(800, 600, 950, -50, false, false), 1F/60);
		assertNull(graph.dragged());
		assertTrue(node.x() != 950 || node.y() != -50, "Released node returns to relaxation");
	}
	
	private static List<ObjectGraph.Bubble> nodes(ObjectGraph.Bubble root){
		var result = new ArrayList<ObjectGraph.Bubble>();
		result.add(root);
		for(var child : root.children()) result.addAll(nodes(child));
		return result;
	}
	private static List<Double> positions(ObjectGraph.Bubble root){
		var result = new ArrayList<Double>();
		for(var node : nodes(root)){
			result.add(node.x());
			result.add(node.y());
			result.add((double)node.age());
		}
		return result;
	}
}
