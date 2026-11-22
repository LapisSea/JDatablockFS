package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.grid.GridCamera;
import com.lapissea.dfs.inspect.display.grid.GridElementsTest;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.vk.BackedVkBuffer;
import com.lapissea.dfs.inspect.display.vk.DrawUtilsVK;
import com.lapissea.dfs.inspect.display.vk.Flags;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.enums.VKPresentMode;
import com.lapissea.dfs.inspect.display.vk.enums.VkBufferUsageFlag;
import com.lapissea.dfs.inspect.display.vk.enums.VkFormat;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageAspectFlag;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageLayout;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageUsageFlag;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageViewType;
import com.lapissea.dfs.inspect.display.vk.enums.VkMemoryPropertyFlag;
import com.lapissea.dfs.inspect.display.vk.enums.VkSampleCountFlag;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.inspect.display.vk.wrap.FrameBuffer;
import com.lapissea.dfs.inspect.display.vk.wrap.RenderPass;
import com.lapissea.dfs.inspect.display.vk.wrap.VkImage;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.dfs.tools.DrawUtils.Range;
import com.lapissea.dfs.tools.DrawUtils.Rect;
import com.lapissea.iterableplus.Iters;
import org.joml.Vector2f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.fail;

/**
 * Reference implementation probing how few token sets a scene could merge into, independently of the
 * production online greedy algorithm. Every primitive is captured individually (dispatch order, drawn
 * area boxes, detail level), then different reordering strategies propose layouts of sets.
 * A layout is legal iff for every pair of primitives whose drawn areas overlap, the earlier dispatched
 * one is also drawn earlier. A naive O(edges) verifier over all overlapping pairs checks this, so a
 * wrong solver can not fool the experiment. Legal layouts are rendered on the GPU (opt-in,
 * -Dbytegrid.gpu=true) and compared pixel-perfect against the unmerged ground truth.
 * If a strategy beats the production set count with a legal layout, the production merge is leaving
 * merging opportunities on the table.
 */
public class MergeReferenceTest{
	private static final int                       WIDTH  = 900, HEIGHT = 600;
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c)                               { return true; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};
	
	/**
	 * CPU only experiment: capture primitives, enumerate all overlap edges, run the strategies and
	 * report verified set counts against the production count.
	 */
	@Test
	public void referenceSolveReport() throws Exception{
		var grid  = new GridUtils.ByteGridSize(16, 4, new Extent2D(WIDTH, HEIGHT));
		var frame = frame();
		List<Prim> prims = capture(grid, frame);
		Stats stats = new Stats();
		System.out.println("captured primitives: " + prims.size() + ", drawn boxes: " + stats.boxes);
		long[] edges = buildEdges(prims, stats);
		System.out.println("overlap edges: " + edges.length + ", rect pair tests: " + stats.rectTests);
		
		int production = productionSetCount(grid, frame);
		System.out.println("production merge sets: " + production);
		
		Map<String, List<List<Prim>>> strategies = new LinkedHashMap<>();
		strategies.put("dispatchRuns (oracle)", dispatchRuns(prims));
		strategies.put("classGrouped", classGrouped(prims));
		strategies.put("topoStickyDispatch", topoSticky(prims, edges, false));
		strategies.put("topoStickyBulk", topoSticky(prims, edges, true));
		for(var e : strategies.entrySet()){
			var violations = verify(prims, e.getValue(), edges);
			System.out.println(e.getKey() + ": " + e.getValue().size() + " sets -> "
			                   + (violations.isEmpty()? "LEGAL" : "ILLEGAL (" + violations.size() + " violations): " + violations.stream().limit(5).toList()));
		}
	}
	
	/**
	 * GPU oracle: every legal layout must render pixel identical to the unmerged scene.
	 * Opt-in real Vulkan render/readback test: -Dbytegrid.gpu=true.
	 */
	@Test
	public void legalLayoutsMatchPixelPerfect() throws Exception{
		if(!Boolean.getBoolean("bytegrid.gpu")) throw new SkipException("Requires a Vulkan device and desktop session");
		var grid  = new GridUtils.ByteGridSize(16, 4, new Extent2D(WIDTH, HEIGHT));
		var frame = frame();
		List<Prim> prims = capture(grid, frame);
		Stats stats = new Stats();
		long[] edges = buildEdges(prims, stats);
		System.out.println("captured primitives: " + prims.size() + ", overlap edges: " + edges.length);
		
		Map<String, List<List<Prim>>> strategies = new LinkedHashMap<>();
		strategies.put("dispatchRuns (oracle)", dispatchRuns(prims));
		strategies.put("topoStickyDispatch", topoSticky(prims, edges, false));
		strategies.put("topoStickyBulk", topoSticky(prims, edges, true));
		var grouped = classGrouped(prims);
		if(verify(prims, grouped, edges).isEmpty()) strategies.put("classGrouped", grouped);
		else System.out.println("classGrouped is ILLEGAL, not rendered: " + verify(prims, grouped, edges).stream().limit(5).toList());
		
		try(var core = new VulkanCore("Merge reference", VKPresentMode.IMMEDIATE);
		    var multi = new MultiRendererBuffer(core);
		    var gc = new DeviceGC.BatchGC();
		    var image = core.device.createImage(WIDTH, HEIGHT, VkFormat.R8G8B8A8_UNORM,
		                                        Flags.of(VkImageUsageFlag.COLOR_ATTACHMENT, VkImageUsageFlag.TRANSFER_SRC),
		                                        VkSampleCountFlag.N1, 1);
		    var memory = image.allocateAndBindRequiredMemory(core.physicalDevice, VkMemoryPropertyFlag.DEVICE_LOCAL);
		    var view = image.createImageView(VkImageViewType.TYPE_2D, image.format, VkImageAspectFlag.COLOR);
		    var readback = core.device.allocateHostBuffer((long)WIDTH*HEIGHT*4, VkBufferUsageFlag.TRANSFER_DST)){
			var size       = new Extent2D(WIDTH, HEIGHT);
			var renderPass = core.getRenderPass(image.format, VkSampleCountFlag.N1, VkImageLayout.TRANSFER_SRC_OPTIMAL, true);
			var plainToken = multi.upload(new MultiRendererBuffer.RenderResource(), build(grid, frame, false), gc);
			var tokens     = new ArrayList<MultiRendererBuffer.RenderToken>();
			for(var strategy : strategies.entrySet()){
				var violations = verify(prims, strategy.getValue(), edges);
				if(!violations.isEmpty()) fail(strategy.getKey() + " is illegal: " + violations.stream().limit(5).toList());
				var buffer = redispatch(grid, strategy.getValue());
				assertEquals(buffer.tokenCount(), strategy.getValue().size(), strategy.getKey() + " redispatch changed set count");
				tokens.add(multi.upload(new MultiRendererBuffer.RenderResource(), buffer, gc));
			}
			try(var framebuffer = renderPass.createFrameBuffer(Map.of(RenderPass.AttachmentSlot.RESULT_IMAGE, view), size)){
				for(var camera : new GridCamera.View[]{GridCamera.View.IDENTITY, new GridCamera.View(4, -300, -150)}){
					var plain = GpuRenderHarness.render(core, multi, grid, plainToken, camera, renderPass, framebuffer, size, image, readback, gc);
					for(int i = 0; i<strategies.size(); i++){
						var pixels = GpuRenderHarness.render(core, multi, grid, tokens.get(i), camera, renderPass, framebuffer, size, image, readback, gc);
						var diff   = GpuRenderHarness.diff(plain, pixels);
						System.out.println(strategies.keySet().toArray()[i] + " at camera " + camera + ": " + (diff == null? "PIXEL IDENTICAL" : diff.pixels() + " pixels differ"));
						if(diff != null)
							fail(strategies.keySet().toArray()[i] + " differs at camera " + camera + ", first at (" + diff.firstPixelIndex()%WIDTH + ", " + diff.firstPixelIndex()/WIDTH + ")" +
							     " strategy=" + diff.firstPixelA() + " plain=" + diff.firstPixelB());
					}
				}
			}
		}
	}
	
	/*
	 * ============================ capture ============================
	 */
	
	/**
	 * One primitive: draw order position, set class (type + detail level), the area it covers on
	 * screen and the payload which is re-dispatched to build sets.
	 */
	record Prim(int dispatch, Class<? extends PrimitiveBuffer.TokenSet> type, float detail, List<Rect> boxes, Object payload){
		String clazz(){ return type.getSimpleName() + "@" + detail; }
	}
	
	static final class Capture implements PrimitiveBuffer{
		final List<Prim>               prims;
		final GridUtils.ByteGridSize   gridSize;
		final List<Rect>               allBoxes = new ArrayList<>();
		private final FontRednerer     font;
		private       float            detail;
		
		Capture(List<Prim> prims, FontRednerer font, GridUtils.ByteGridSize gridSize){
			this.prims = prims;
			this.font = font;
			this.gridSize = gridSize;
		}
		
		private void add(Class<? extends TokenSet> type, List<Rect> boxes, Object payload){
			allBoxes.addAll(boxes);
			prims.add(new Prim(prims.size(), type, detail, boxes, payload));
		}
		
		@Override
		public FontRednerer getFontRender(){ return font; }
		@Override
		public float minimumBytePixels(TokenSet tokens){ return detail; }
		@Override
		public void withMinimumBytePixels(float minimum, Runnable render){
			float previous = detail;
			detail = Math.max(previous, minimum);
			try{ render.run(); }finally{ detail = previous; }
		}
		@Override
		public void renderMeshes(List<Geometry.IndexedMesh> mesh){
			for(var m : mesh)add(TokenSet.Meshes.class, List.of(m.boundingBox()), m);
		}
		@Override
		public void renderLines(List<? extends Path> paths){
			for(var p : paths){
				var line = p.toPoints();
				add(TokenSet.Meshes.class, stripBoxes(line), Geometry.generateThickLineMesh(line));
			}
		}
		@Override
		public void renderFont(List<MsdfFontRender.StringDraw> strings){
			for(var s : strings)add(TokenSet.Strings.class, List.of(s.boundingBox(font)), s);
		}
		@Override
		public void renderBytes(long dataOffset, byte[] data, Iterable<ByteGridRender.DrawRange> ranges, Iterable<ByteGridRender.IOEvent> ioEvents){
			List<ByteGridRender.DrawRange> rs = Iters.from(ranges).toList();
			List<ByteGridRender.IOEvent>   io = Iters.from(ioEvents).toList();
			if(rs.isEmpty()){
				if(!io.isEmpty())add(TokenSet.ByteEvents.class, ioBoxes(io), new ByteToken(dataOffset, data, List.of(), io));
				return;
			}
			for(int i = 0; i<rs.size(); i++){
				// io events are drawn after the ranges of the whole call, so they ride with the last
				// range primitive to keep that relative order in any split layout.
				boolean last = i == rs.size() - 1;
				List<Rect>   boxes  = new ArrayList<>(quads(rs.get(i)));
				Iterable<ByteGridRender.IOEvent> events = List.of();
				if(last && !io.isEmpty()){
					boxes.addAll(ioBoxes(io));
					events = io;
				}
				add(TokenSet.ByteEvents.class, boxes, new ByteToken(dataOffset, data, List.of(rs.get(i)), events));
			}
		}
		
		private List<Rect> ioBoxes(List<ByteGridRender.IOEvent> ioEvents){
			List<Rect> rects = new ArrayList<>();
			for(var e : ioEvents){
				var mesh = new Geometry.IndexedMesh(new VertexBuilder(1 + 4*4), new IndexBuilder(1 + 6*4));
				DrawUtilsVK.fillByteRange(gridSize, mesh, Col.RED, new Range(e.from(), e.to()));
				for(Rect bb : quadRects(mesh))
					// same shrink as MergingPrimitiveBuffer.computeBytesRects
					rects.add(Rect.ofFromTo(bb.x() + gridSize.byteSize()*2/3, bb.y() + gridSize.byteSize()*2/3, bb.xTo(), bb.yTo()));
			}
			return rects;
		}
		
		private List<Rect> quads(ByteGridRender.DrawRange range){
			var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
			DrawUtilsVK.fillByteRange(gridSize, mesh, Col.RED, new Range(range.from(), range.to()));
			return quadRects(mesh);
		}
		
		@Override
		public int tokenCount(){ return prims.size(); }
		@Override
		public Iterable<TokenSet> tokens(){ return List.of(); }
	}
	
	static List<Prim> capture(GridUtils.ByteGridSize grid, SessionSetView.FrameData frame) throws Exception{
		List<Prim> prims = new ArrayList<>();
		var scene = new GridScene(new Capture(prims, FONT, grid), frame, grid);
		scene.build();
		return prims;
	}
	
	private static List<Rect> quadRects(Geometry.IndexedMesh mesh){
		List<Rect> res = new ArrayList<>();
		for(int i = 0; i<mesh.verts().size(); i+=4){
			var min = new Vector2f(mesh.verts().getPos(i));
			var max = new Vector2f(min);
			for(int v = i+1; v<i+4; v++){
				min.min(new Vector2f(mesh.verts().getPos(v)));
				max.max(new Vector2f(mesh.verts().getPos(v)));
			}
			res.add(Rect.ofFromTo(min, max));
		}
		return res;
	}
	
	/** Same conservative strip boxes as MergingPrimitiveBuffer.lineAreaBoxes. */
	private static List<Rect> stripBoxes(Path.PointsLine line){
		List<Rect> res = new ArrayList<>();
		var      pts   = line.points();
		int      segments = line.cyclic()? pts.size() : pts.size() - 1;
		float    pad   = line.width();
		for(int i = 0; i<segments; i++){
			var a = pts.get(i);
			var b = pts.get((i+1)%pts.size());
			res.add(Rect.ofFromTo(
				new Vector2f(Math.min(a.x, b.x) - pad, Math.min(a.y, b.y) - pad),
				new Vector2f(Math.max(a.x, b.x) + pad, Math.max(a.y, b.y) + pad)
			));
		}
		return res;
	}
	
	/*
	 * ============================ overlap edges ============================
	 */
	
	static final class Stats{
		int boxes, rectTests;
	}
	
	/**
	 * All pairs of primitives whose drawn areas overlap, as dispatch order constraints.
	 * Naive sweep over boxes: sorted by x, forward scan while x ranges still touch.
	 */
	static long[] buildEdges(List<Prim> prims, Stats stats){
		List<float[]> rectList = new ArrayList<>();
		List<Integer> rectPrim = new ArrayList<>();
		for(var p : prims)
			for(Rect r : p.boxes()){
				if(r.xTo() <= r.x() || r.yTo() <= r.y()) continue;
				rectList.add(new float[]{r.x(), r.y(), r.xTo(), r.yTo()});
				rectPrim.add(p.dispatch());
				stats.boxes++;
			}
		int n = rectList.size();
		Integer[] order = new Integer[n];
		for(int i = 0; i<n; i++)order[i] = i;
		float[] xs = new float[n];
		for(int i = 0; i<n; i++)xs[i] = rectList.get(i)[0];
		java.util.Arrays.sort(order, Comparator.comparingInt(i -> (int)(xs[i]*64)));// quantized sort key is good enough for windowing
		var edges = new LinkedHashSet<Long>();
		for(int ii = 0; ii<n; ii++){
			int    i  = order[ii];
			float[] a = rectList.get(i);
			for(int jj = ii+1; jj<n; jj++){
				int    j  = order[jj];
				float[] b = rectList.get(j);
				if(b[0] >= a[2]) break;
				if(b[3] <= a[1] || b[1] >= a[3]) continue;
				stats.rectTests++;
				int pa = rectPrim.get(i), pb = rectPrim.get(j);
				if(pa != pb)edges.add(((long)Math.min(pa, pb) << 32) | Math.max(pa, pb));
			}
		}
		long[] res = new long[edges.size()];
		int    k   = 0;
		for(long e : edges)res[k++] = e;
		return res;
	}
	
	private static boolean overlap(List<Rect> a, List<Rect> b){
		for(Rect r : a)
			for(Rect o : b)
				if(r.overlaps(o)) return true;
		return false;
	}
	
	/*
	 * ============================ naive verifier ============================
	 */
	
	/**
	 * Checks a layout of runs (each run = one set, drawn in list order; runs drawn in order) against
	 * every dispatch order constraint. Returns empty list iff the layout is legal.
	 */
	static List<String> verify(List<Prim> prims, List<List<Prim>> runs, long[] edges){
		var          violations = new ArrayList<String>();
		int          n          = prims.size();
		var          pos        = new IdentityHashMap<Prim, Integer>();
		int          seen       = 0;
		for(int r = 0; r<runs.size(); r++){
			var run = runs.get(r);
			if(run.isEmpty()){
				violations.add("empty run " + r);
				continue;
			}
			for(int m = 0; m<run.size(); m++){
				var prim = run.get(m);
				if(pos.put(prim, r*(n + 1) + m) != null) violations.add("primitive " + prim.dispatch() + " placed twice");
				seen++;
				if(prim.type() != run.getFirst().type() || prim.detail() != run.getFirst().detail())
					violations.add("run " + r + " is not homogeneous (primitive " + prim.dispatch() + ")");
			}
		}
		if(seen != n) violations.add("placed " + seen + " of " + n + " primitives");
		for(long edge : edges){
			int a = (int)(edge >> 32), b = (int)edge;
			int pa = pos.getOrDefault(prims.get(a), Integer.MIN_VALUE), pb = pos.getOrDefault(prims.get(b), Integer.MIN_VALUE);
			if(pa >= pb)
				violations.add("dispatch " + a + " (" + prims.get(a).clazz() + ") must draw before " + b + " (" + prims.get(b).clazz()
				               + ") but positions " + pa + " >= " + pb);
		}
		return violations;
	}
	
	/*
	 * ============================ strategies ============================
	 */
	
	/** Layout of the unmerged buffer: dispatch order, only consecutive same class primitives share a set. */
	static List<List<Prim>> dispatchRuns(List<Prim> prims){
		var runs = new ArrayList<List<Prim>>();
		for(var p : prims){
			if(!runs.isEmpty() && runs.getLast().getFirst().clazz().equals(p.clazz()))
				runs.getLast().add(p);
			else runs.add(new ArrayList<>(List.of(p)));
		}
		return runs;
	}
	
	/**
	 * Theoretical minimum: one set per class (type + detail), ordered by first dispatch.
	 * Only legal if no overlap ever crosses the grouping against dispatch direction.
	 */
	static List<List<Prim>> classGrouped(List<Prim> prims){
		var byClass = new LinkedHashMap<String, List<Prim>>();
		for(var p : prims)byClass.computeIfAbsent(p.clazz(), ignored -> new ArrayList<>()).add(p);
		return new ArrayList<>(byClass.values());
	}
	
	/**
	 * Greedy linear extension of the overlap DAG, sticking to the current class as long as possible to
	 * maximize run (=set) merging. When stuck, the next class is the one with the lowest dispatch
	 * available, or with bulk mode the class holding the most available primitives.
	 */
	static List<List<Prim>> topoSticky(List<Prim> prims, long[] edges, boolean bulkMode){
		int n = prims.size();
		List<List<Integer>> succ = new ArrayList<>();
		for(int i = 0; i<n; i++)succ.add(new ArrayList<>());
		var predCount = new int[n];
		for(long edge : edges){
			int a = (int)(edge >> 32), b = (int)edge;
			succ.get(a).add(b);
			predCount[b]++;
		}
		var rem = predCount.clone();
		var placed  = new boolean[n];
		var order   = new ArrayList<Prim>(n);
		String lastClass = null;
		for(int left = n; left>0; ){
			int pick = -1;
			for(int i = 0; i<n; i++)
				if(!placed[i] && rem[i] == 0 && prims.get(i).clazz().equals(lastClass)){ pick = i; break; }
			if(pick<0){
				if(bulkMode){
					int bestCount = 0, bestPrim = -1, bestDispatch = Integer.MAX_VALUE;
					var counts = new LinkedHashMap<String, int[]>();
					var first  = new LinkedHashMap<String, Integer>();
					for(int i = 0; i<n; i++)
						if(!placed[i] && rem[i] == 0){
							String c = prims.get(i).clazz();
							counts.computeIfAbsent(c, ignored -> new int[1])[0]++;
							first.putIfAbsent(c, i);
						}
					for(var e : counts.entrySet())
						if(e.getValue()[0] > bestCount || (e.getValue()[0] == bestCount && first.get(e.getKey())<bestDispatch)){
							bestCount = e.getValue()[0];
							bestPrim = first.get(e.getKey());
							bestDispatch = first.get(e.getKey());
						}
					pick = bestPrim;
				}else{
					for(int i = 0; i<n; i++)
						if(!placed[i] && rem[i] == 0){ pick = i; break; }
				}
				lastClass = null;
			}
			if(pick<0) throw new IllegalStateException("DAG deadlock, this can not happen: lowest dispatch is always available");
			placed[pick] = true;
			left--;
			for(int s : succ.get(pick))rem[s]--;
			order.add(prims.get(pick));
			lastClass = prims.get(pick).clazz();
		}
		return dispatchRuns(order);
	}
	
	/*
	 * ============================ re-dispatch ============================
	 */
	
	/**
	 * Replays a layout of runs into an unmerged buffer: one withMinimumBytePixels scope per run makes
	 * each run exactly one set, because the buffer never merges when merging is off.
	 */
	static MergingPrimitiveBuffer redispatch(GridUtils.ByteGridSize grid, List<List<Prim>> runs){
		var out = new MergingPrimitiveBuffer(FONT, grid, false);
		for(var run : runs){
			float detail = run.getFirst().detail();
			out.withMinimumBytePixels(detail, () -> {
				for(var p : run){
					switch(p.payload()){
						case Geometry.IndexedMesh m -> out.renderMeshes(List.of(m));
						case MsdfFontRender.StringDraw s -> out.renderFont(s);
						case PrimitiveBuffer.ByteToken t -> out.renderBytes(t.dataOffset(), t.data(), t.ranges(), t.ioEvents());
						default -> throw new IllegalStateException("unknown payload " + p.payload());
					}
				}
			});
		}
		return out;
	}
	
	private static int productionSetCount(GridUtils.ByteGridSize grid, SessionSetView.FrameData frame) throws Exception{
		var buffer = new MergingPrimitiveBuffer(FONT, grid, true);
		var scene  = new GridScene(buffer, frame, grid);
		scene.build();
		buffer.tokens();
		return buffer.tokenCount();
	}
	
	/*
	 * ============================ gpu harness ============================
	 */
	
	private static SessionSetView.FrameData frame() throws Exception{
		var cluster = Cluster.emptyMem();
		for(int i = 0; i<5; i++)cluster.roots().builder("values" + i).withGenerator(GridElementsTest.Values::new).request();
		// GridScene opens its own providers over the frame contents, so hand it an unclaimed view
		// instead of the cluster's source (which is owned by the cluster and would be rejected).
		return new SessionSetView.FrameData(MemoryData.viewOf(cluster.getSource().readAll()), IPC.RangeSet.EMPTY, "");
	}
	
	private static MergingPrimitiveBuffer build(GridUtils.ByteGridSize grid, SessionSetView.FrameData frame, boolean merge) throws Exception{
		var buffer = new MergingPrimitiveBuffer(FONT, grid, merge);
		var scene  = new GridScene(buffer, frame, grid);
		scene.build();
		return buffer;
	}
}
