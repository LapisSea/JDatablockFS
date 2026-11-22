package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.grid.RectSet;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.vk.DrawUtilsVK;
import com.lapissea.dfs.tools.DrawUtils.Range;
import com.lapissea.dfs.tools.DrawUtils.Rect;
import com.lapissea.dfs.utils.RawRandom;
import com.lapissea.iterableplus.IterablePP;
import com.lapissea.iterableplus.Iters;
import org.joml.Vector2f;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Collects the primitives of one scene and groups them into the fewest draw sets possible.
 * Merging may only reorder primitives which do not overlap each other: anything drawn on top of
 * something else must stay drawn after it.
 * With merging off every primitive keeps its dispatch order, one after another, which is the
 * ground truth the merging must always render identical to (proven by MergePixelIdentityTest).
 * With merging on each primitive is captured individually first, and once the whole scene is
 * known, {@link #solve()} reorders them into runs of one primitive type each: greedily taking the
 * lowest dispatched primitive which is not blocked yet, preferring to stay on the current type
 * while the constraints allow. This collapses unrelated regions into one set per type and much
 * more, which the online per-batch appending could never reach.
 */
public final class MergingPrimitiveBuffer implements PrimitiveBuffer{
	
	public record SpatialToken<T extends TokenSet>(T tokens, RectSet areas, float minimumBytePixels){ }
	
	public final List<SpatialToken<?>> tokens = new ArrayList<>();
	
	/**
	 * One primitive captured for the offline merge: its set class (type + detail level), the area it
	 * covers on screen and the payload which is re-dispatched into the solved sets. The index in the
	 * pending list is the dispatch order.
	 */
	private record Prim(Class<? extends TokenSet> type, float detail, List<Rect> boxes, Object payload){ }
	
	private final FontRednerer           fontRednerer;
	private final GridUtils.ByteGridSize gridSize;
	
	private final boolean                          merge;
	private       float                            minimumBytePixels;
	private final IdentityHashMap<TokenSet, Float> detailLevels = new IdentityHashMap<>();
	private final List<Prim>                       pending      = new ArrayList<>();
	private       boolean                          solved       = true;
	
	@Override
	public void withMinimumBytePixels(float minimum, Runnable render){
		float previous = minimumBytePixels;
		minimumBytePixels = Math.max(previous, minimum);
		try{ render.run(); }finally{ minimumBytePixels = previous; }
	}
	@Override
	public float minimumBytePixels(TokenSet tokens){ return detailLevels.getOrDefault(tokens, 0F); }
	@Override
	public FontRednerer getFontRender(){ return fontRednerer; }
	
	public MergingPrimitiveBuffer(FontRednerer fontRednerer, GridUtils.ByteGridSize gridSize, boolean merge){
		this.fontRednerer = fontRednerer;
		this.gridSize = gridSize;
		this.merge = merge;
	}
	
	@Override
	public IterablePP<TokenSet> tokens(){
		ensureSolved();
		return Iters.from(tokens).map(SpatialToken::tokens);
	}
	
	@Override
	public int tokenCount(){
		ensureSolved();
		return tokens.size();
	}
	@Override
	public void finalizeBuffer(){
		ensureSolved();
	}
	private synchronized void ensureSolved(){
		if(merge && !solved){
			solve();
			solved = true;
		}
	}
	
	/*
	 * ============================ primitive capture (merge on) / direct sets (merge off) ============================
	 */
	
	@Override
	public void renderMeshes(List<Geometry.IndexedMesh> mesh){
		if(mesh.isEmpty()){
			return;
		}
		if(!merge){
			var set = getTokenSet(TokenSet.Meshes.class);
			for(var m : mesh){
				set.tokens().meshes().add(m);
				set.areas().add(m.boundingBox());
			}
			return;
		}
		solved = false;
		for(var m : mesh){
			pending.add(new Prim(TokenSet.Meshes.class, minimumBytePixels, List.of(m.boundingBox()), m));
		}
	}
	
	@Override
	public void renderLines(List<? extends Path> paths){
		if(paths.isEmpty()){
			return;
		}
		if(!merge){
			var set = getTokenSet(TokenSet.Meshes.class);
			for(var p : paths){
				var line = p.toPoints();
				set.tokens().meshes().add(Geometry.generateThickLineMesh(line));
				lineAreaBoxes(line).forEach(set.areas()::add);
			}
			return;
		}
		solved = false;
		for(var p : paths){
			var line = p.toPoints();
			pending.add(new Prim(TokenSet.Meshes.class, minimumBytePixels, lineAreaBoxes(line), Geometry.generateThickLineMesh(line)));
		}
	}
	
	/**
	 * The drawn area of a stroked path is the strip of each segment, not the whole bounding box:
	 * the frame around a struct must not block merging with the content it only surrounds.
	 * The padding covers miter joint protrusions at corners.
	 */
	private static List<Rect> lineAreaBoxes(Path.PointsLine line){
		List<Rect> res      = new ArrayList<>();
		var        pts      = line.points();
		int        segments = line.cyclic()? pts.size() : pts.size() - 1;
		float      pad      = line.width();
		for(int i = 0; i<segments; i++){
			var a = pts.get(i);
			var b = pts.get((i + 1)%pts.size());
			res.add(Rect.ofFromTo(
				new Vector2f(Math.min(a.x, b.x) - pad, Math.min(a.y, b.y) - pad),
				new Vector2f(Math.max(a.x, b.x) + pad, Math.max(a.y, b.y) + pad)
			));
		}
		return res;
	}
	
	private float textDetail(MsdfFontRender.StringDraw s){
		return Math.max(minimumBytePixels, MsdfFontRender.minimumBytePixels(s, gridSize.byteSize()));
	}
	
	@Override
	public void renderFont(List<MsdfFontRender.StringDraw> strings){
		if(strings.isEmpty()){
			return;
		}
		if(!merge){
			for(var s : strings){
				var set = getTokenSet(TokenSet.Strings.class, textDetail(s));
				set.tokens().add(s);
				set.areas().add(s.boundingBox(fontRednerer));
			}
			return;
		}
		solved = false;
		for(var s : strings){
			pending.add(new Prim(TokenSet.Strings.class, textDetail(s), List.of(s.boundingBox(fontRednerer)), s));
		}
	}
	
	@Override
	public void renderBytes(long dataOffset, byte[] data, Iterable<ByteGridRender.DrawRange> ranges, Iterable<ByteGridRender.IOEvent> ioEvents){
		if(!merge){
			var set = getTokenSet(TokenSet.ByteEvents.class);
			for(Rect rect : computeBytesRects(ranges, ioEvents)){
				set.areas().add(rect);
			}
			set.tokens().add(dataOffset, data, ranges, ioEvents);
			return;
		}
		solved = false;
		List<ByteGridRender.DrawRange> rs = Iters.from(ranges).toList();
		List<ByteGridRender.IOEvent>   io = Iters.from(ioEvents).toList();
		if(rs.isEmpty()){
			if(!io.isEmpty()){
				pending.add(new Prim(TokenSet.ByteEvents.class, minimumBytePixels, ioRects(io), new ByteToken(dataOffset, data, List.of(), io)));
			}
			return;
		}
		for(int i = 0; i<rs.size(); i++){
			// one primitive per range keeps single blocked ranges from locking whole calls out of
			// the merge. The io events draw after the ranges of the call, so they ride with the last
			// range primitive to keep that relative order in any reordering.
			boolean                          last   = i == rs.size() - 1;
			List<Rect>                       boxes  = rangeRects(new Range(rs.get(i).from(), rs.get(i).to()));
			Iterable<ByteGridRender.IOEvent> events = List.of();
			if(last && !io.isEmpty()){
				boxes = new ArrayList<>(boxes);
				boxes.addAll(ioRects(io));
				events = io;
			}
			pending.add(new Prim(TokenSet.ByteEvents.class, minimumBytePixels, boxes, new ByteToken(dataOffset, data, List.of(rs.get(i)), events)));
		}
	}
	
	/*
	 * ============================ solved layout ============================
	 */
	
	private static final AtomicInteger       TYPE_ID_COUNT = new AtomicInteger();
	private static final ClassValue<Integer> TYPE_IDS      = new ClassValue<>(){
		
		@Override
		protected Integer computeValue(Class<?> type){
			return TYPE_ID_COUNT.incrementAndGet();
		}
	};
	
	/**
	 * Reorders all captured primitives into the fewest same-class runs which respect every overlap
	 * constraint: if two primitives overlap, the earlier dispatched one must also be drawn earlier.
	 * The layout is built by a greedy linear extension: always place the lowest dispatched unblocked
	 * primitive, preferring ones of the class currently being placed, which maximizes how long each
	 * run (one draw set) continues instead of starting a new set behind every blocker.
	 * <p>
	 * Deliberately a thin sequence of phases so a sampling profiler can attribute time to each and
	 * they can be exercised on their own: {@link #scanClasses} (class per primitive),
	 * {@link #collectAreas} (flatten the drawn boxes), {@link #findOverlaps} (dispatch-order edges),
	 * {@link #buildGraph} (CSR successor lists), {@link #scheduleRuns} (greedy order) and
	 * {@link #emitSets} (build the draw sets).
	 * Run with -Dmerge.debug=true to print the per-phase solve times.
	 */
	private synchronized void solve(){
		boolean dbg = Boolean.getBoolean("merge.debug");
		long    t0  = System.nanoTime();
		tokens.clear();
		detailLevels.clear();
		int n = pending.size();
		if(n == 0){
			return;
		}
		
		ClassScan classes = scanClasses();
		RectAreas areas   = collectAreas();
		if(dbg){
			System.out.println("[solve] prims=" + n + " rects=" + areas.count() + " classes=" + classes.classCount()
			                   + " setup=" + (System.nanoTime() - t0)/1_000_000 + "ms");
		}
		
		long t1       = System.nanoTime();
		var  overlaps = findOverlaps(areas);
		if(dbg){
			System.out.println("[solve] overlaps=" + (System.nanoTime() - t1)/1_000_000 + "ms edges=" + overlaps.count());
		}
		
		long t2    = System.nanoTime();
		var  graph = buildGraph(overlaps, n);
		if(dbg){
			System.out.println("[solve] graph=" + (System.nanoTime() - t2)/1_000_000 + "ms");
		}
		
		long  t3    = System.nanoTime();
		int[] order = scheduleRuns(graph, classes);
		if(dbg){
			System.out.println("[solve] greedy=" + (System.nanoTime() - t3)/1_000_000 + "ms");
		}
		
		emitSets(order, classes);
		pending.clear();
	}
	private ClassScan scanClasses(){
		int n = pending.size();
		// a class is one primitive type at one detail level, sets never mix classes
		int[]  classOf    = new int[n];
		long[] classKeys  = new long[8];
		int    classCount = 0;
		for(int i = 0; i<n; i++){
			var  type   = pending.get(i).type();
			int  typeId = TYPE_IDS.get(type);
			long key    = ((long)typeId<<32)|(Float.floatToRawIntBits(pending.get(i).detail())&0xFFFFFFFFL);
			int  cls    = -1;
			for(int c = 0; c<classCount; c++){
				if(classKeys[c] == key){ cls = c; break; }
			}
			if(cls<0){
				if(classCount == classKeys.length){
					classKeys = Arrays.copyOf(classKeys, classKeys.length*2);
				}
				classKeys[classCount] = key;
				cls = classCount++;
			}
			classOf[i] = cls;
		}
		return new ClassScan(classOf, classCount);
	}
	private record ClassScan(int[] classOf, int classCount){ }
	
	/**
	 * Every primitive's drawn boxes flattened into parallel arrays for the overlap sweep: the owning
	 * primitive, and the box edges. Boxes with no area are dropped, they can never overlap.
	 */
	private record RectAreas(int count, int[] prim, float[] x, float[] y, float[] xTo, float[] yTo){ }
	
	private RectAreas collectAreas(){
		int rectTotal = 0;
		for(var p : pending){
			for(Rect r : p.boxes()){
				if(r.xTo()>r.x() && r.yTo()>r.y()){
					rectTotal++;
				}
			}
		}
		var prim = new int[rectTotal];
		var xs   = new float[rectTotal];
		var ys   = new float[rectTotal];
		var xsTo = new float[rectTotal];
		var ysTo = new float[rectTotal];
		int rc   = 0;
		int n    = pending.size();
		for(int i = 0; i<n; i++){
			for(Rect r : pending.get(i).boxes()){
				if(r.xTo()<=r.x() || r.yTo()<=r.y()){
					continue;
				}
				prim[rc] = i;
				xs[rc]   = r.x();
				ys[rc]   = r.y();
				xsTo[rc] = r.xTo();
				ysTo[rc] = r.yTo();
				rc++;
			}
		}
		return new RectAreas(rc, prim, xs, ys, xsTo, ysTo);
	}
	
	/**
	 * Rects bucketed by an integer row key, a counting sort over the dense bounded row range.
	 * {@code index[r]} is where bucket {@code r} begins in {@code items}.
	 */
	private record RowBuckets(int[] index, int[] items){
		int from(int row){ return index[row]; }
		int to(int row)  { return index[row + 1]; }
		int get(int i)   { return items[i]; }
	}
	/** @param keys row key per item, all within {@code [offset, offset + bucketCount)} */
	private static RowBuckets bucketByRow(int[] keys, int offset, int bucketCount){
		var startsAt = new int[bucketCount + 1];
		for(int key : keys){
			startsAt[key - offset + 1]++;
		}
		for(int b = 0; b<bucketCount; b++){
			startsAt[b + 1] += startsAt[b];
		}
		var items  = new int[keys.length];
		var cursor = startsAt.clone();
		for(int i = 0; i<keys.length; i++){
			items[cursor[keys[i] - offset]++] = i;
		}
		return new RowBuckets(startsAt, items);
	}
	
	/** Raw dispatch-order edges as packed {@code (min << 32) | max}; may contain duplicates. */
	private record Edges(long[] data, int count){ }
	
	/**
	 * Enumerates every pair of primitives whose drawn areas overlap, packed as dispatch-order
	 * constraints {@code (from, to)} with {@code from < to}. The result is not deduplicated: the
	 * scheduler counts an edge per occurrence, and every occurrence of a pair carries the same
	 * {@code from}, so duplicate edges cancel out of the in-degree exactly like the original. That
	 * lets the sweep stream straight into a flat array instead of paying for a multi million entry
	 * hash set.
	 * <p>
	 * Rects are swept row by row in slabs of one byte height. A rect becomes active on the row where
	 * it starts and is retired after its last row, and each rect is tested against the active set at
	 * the moment it starts. Two overlapping rects share at least the row in which the later one
	 * starts, and the earlier one is still active by then, so the pair is emitted exactly there and
	 * never met again. Anchoring each pair to that row is the key change over re-scanning every slab
	 * a rect spans: for scenes whose rects span dozens of rows that repeated scan was nearly all of
	 * the solve's time.
	 */
	private Edges findOverlaps(RectAreas areas){
		int     rc   = areas.count();
		int[]   prim = areas.prim();
		float[] xs   = areas.x();
		float[] ys   = areas.y();
		float[] xsTo = areas.xTo();
		float[] ysTo = areas.yTo();
		var     edges = new long[Math.max(1024, rc)];
		int     ec    = 0;
		if(rc == 0){
			return new Edges(edges, 0);
		}
		
		float slabH  = gridSize.byteSize();
		var   rowLo  = new int[rc];
		var   rowHi  = new int[rc];
		int   minRow = Integer.MAX_VALUE, maxRow = Integer.MIN_VALUE;
		for(int i = 0; i<rc; i++){
			int r0 = (int)Math.floor(ys[i]/slabH);
			int r1 = (int)Math.ceil(ysTo[i]/slabH) - 1;
			if(r1<r0){
				r1 = r0;
			}
			rowLo[i] = r0;
			rowHi[i] = r1;
			if(r0<minRow){
				minRow = r0;
			}
			if(r1>maxRow){
				maxRow = r1;
			}
		}
		
		int rows = maxRow - minRow + 1;
		// starts[r] holds the rects whose first row is minRow + r.
		var starts = bucketByRow(rowLo, minRow, rows);
		// A rect must be retired before the row after its last one, so bucket rowHi + 1 by the same
		// offset; every retiree for the transition into row r then lands at index r - minRow.
		var rowHiPlusOne = new int[rc];
		for(int i = 0; i<rc; i++){
			rowHiPlusOne[i] = rowHi[i] + 1;
		}
		var ends = bucketByRow(rowHiPlusOne, minRow, rows + 1);
		
		// The active set is a struct-of-arrays: the inner scan then walks contiguous bounds instead
		// of chasing rect indices through the (much larger) global area arrays, which keeps it in
		// cache. activeId/activePos are only needed to swap-remove in O(1).
		var activeId  = new int[rc];
		var activePrim = new int[rc];
		var aX        = new float[rc];
		var aY        = new float[rc];
		var aXTo      = new float[rc];
		var aYTo      = new float[rc];
		var activePos = new int[rc];
		Arrays.fill(activePos, -1);
		int activeCount = 0;
		
		var rowKeys = new long[64];
		var open    = new int[64];
		
		for(int row = minRow; row<=maxRow; row++){
			int bucket = row - minRow;
			for(int k = ends.from(bucket), e = ends.to(bucket); k<e; k++){
				int i   = ends.get(k);
				int pos = activePos[i];
				if(pos<0){
					continue;
				}
				int last = --activeCount;
				int move = activeId[last];
				activeId[pos]    = move;
				activePrim[pos]  = activePrim[last];
				aX[pos]          = aX[last];
				aY[pos]          = aY[last];
				aXTo[pos]        = aXTo[last];
				aYTo[pos]        = aYTo[last];
				activePos[move]  = pos;
				activePos[i]     = -1;
			}
			int startFrom = starts.from(bucket), startTo = starts.to(bucket);
			if(startFrom == startTo){
				continue;
			}
			
			// Every pair to find this row has a rect starting here: starts against the already active
			// rects, and starts against each other. A row spans the whole grid width, so instead of
			// testing each start against every active rect, the row is swept along x too. Sorted by
			// left edge, a rect only has to be tested against the rects still open at its left edge,
			// which is about as many as are stacked there, not as many as fit in the row.
			int m = activeCount + startTo - startFrom;
			if(rowKeys.length<m){
				int cap = Math.max(m, rowKeys.length*2);
				rowKeys = new long[cap];
				open = new int[cap];
			}
			for(int a = 0; a<activeCount; a++){
				rowKeys[a] = ((long)sortableBits(aX[a])<<32)|a;
			}
			for(int k = startFrom; k<startTo; k++){
				int j = activeCount + k - startFrom;
				rowKeys[j] = ((long)sortableBits(xs[starts.get(k)])<<32)|j;
			}
			Arrays.sort(rowKeys, 0, m);
			
			int openCount = 0;
			for(int s = 0; s<m; s++){
				int   j      = (int)rowKeys[s];
				// rows below activeCount are active rects, the rest index the starts of this row
				boolean jStart = j>=activeCount;
				int   ji     = jStart? starts.get(startFrom + j - activeCount) : -1;
				float x      = jStart? xs[ji] : aX[j];
				float y      = jStart? ys[ji] : aY[j];
				float yTo    = jStart? ysTo[ji] : aYTo[j];
				int   pj     = jStart? prim[ji] : activePrim[j];
				
				int kept = 0;
				for(int o = 0; o<openCount; o++){
					int     q      = open[o];
					boolean qStart = q>=activeCount;
					int     qi     = qStart? starts.get(startFrom + q - activeCount) : -1;
					// sorted by left edge, so only the right edge can end the x overlap
					if((qStart? xsTo[qi] : aXTo[q])<=x){
						continue;
					}
					open[kept++] = q;
					// pairs of two active rects were found on the row the later one started
					if(!jStart && !qStart){
						continue;
					}
					if((qStart? ys[qi] : aY[q])>=yTo || y>=(qStart? ysTo[qi] : aYTo[q])){
						continue;
					}
					int pq = qStart? prim[qi] : activePrim[q];
					if(pj == pq){
						continue;
					}
					if(ec == edges.length){
						edges = Arrays.copyOf(edges, edges.length*2);
					}
					edges[ec++] = pj<pq? ((long)pq<<32)|(pj&0xFFFFFFFFL) : ((long)pj<<32)|(pq&0xFFFFFFFFL);
				}
				openCount = kept;
				open[openCount++] = j;
			}
			
			for(int k = startFrom; k<startTo; k++){
				int   i    = starts.get(k);
				int   pi   = prim[i];
				float xi   = xs[i];
				float yi   = ys[i];
				float xiTo = xsTo[i];
				float yiTo = ysTo[i];
				int p = activeCount++;
				activeId[p]   = i;
				activePrim[p] = pi;
				aX[p]         = xi;
				aY[p]         = yi;
				aXTo[p]       = xiTo;
				aYTo[p]       = yiTo;
				activePos[i]  = p;
			}
		}
		return new Edges(edges, ec);
	}
	
	/** Float bits as an int with the same order as the floats, for sorting floats inside long keys. */
	private static int sortableBits(float f){
		int bits = Float.floatToRawIntBits(f);
		return bits^((bits>>31)&0x7FFFFFFF);
	}
	
	/** Successor lists in CSR form plus the in-degree of every primitive. */
	private record Graph(int[] succStart, int[] succ, int[] predCount){ }
	
	private static Graph buildGraph(Edges edges, int n){
		var data      = edges.data();
		int count     = edges.count();
		var predCount = new int[n];
		var succLen   = new int[n];
		for(int i = 0; i<count; i++){
			long pair = data[i];
			// low 32 bits are the earlier dispatch, high 32 bits the later one
			succLen[(int)pair]++;
			predCount[(int)(pair>>>32)]++;
		}
		var succStart = new int[n + 1];
		for(int i = 0; i<n; i++){
			succStart[i + 1] = succStart[i] + succLen[i];
		}
		var succ   = new int[succStart[n]];
		var cursor = succStart.clone();
		for(int i = 0; i<count; i++){
			long pair = data[i];
			int  from = (int)pair;
			succ[cursor[from]++] = (int)(pair>>>32);
		}
		return new Graph(succStart, succ, predCount);
	}
	
	private static int[] scheduleRuns(Graph graph, ClassScan classes){
		int[] classOf    = classes.classOf();
		int   classCount = classes.classCount();
		int   n          = classOf.length;
		var   rem        = graph.predCount().clone();
		var   succStart  = graph.succStart();
		var   succ       = graph.succ();
		
		// Greedy linear extension: lowest dispatch first, sticking to the current class as long as
		// unblocked primitives of it remain, which keeps each run of one type (one set) as long as
		// possible. Queues are plain int min-heaps, so no index is ever boxed.
		var available = new IntMinHeap(n);
		var byClass   = new IntMinHeap[classCount];
		for(int c = 0; c<classCount; c++){
			byClass[c] = new IntMinHeap(Math.max(4, n/classCount));
		}
		for(int i = 0; i<n; i++){
			if(rem[i] == 0){
				available.add(i);
				byClass[classOf[i]].add(i);
			}
		}
		var order  = new int[n];
		var placed = new boolean[n];
		int lastClass = -1, oc = 0;
		for(int left = n; left>0; ){
			int p = -1;
			if(lastClass>=0){
				var q = byClass[lastClass];
				while(!q.isEmpty()){
					int c = q.poll();
					if(!placed[c]){ p = c; break; }
				}
			}
			if(p<0){
				while(!available.isEmpty()){
					int c = available.poll();
					if(!placed[c]){ p = c; break; }
				}
			}
			if(p<0){
				throw new IllegalStateException("Merge scheduling deadlock, this can not happen");
			}
			placed[p] = true;
			left--;
			order[oc++] = p;
			lastClass = classOf[p];
			for(int s = succStart[p], e = succStart[p + 1]; s<e; s++){
				int t = succ[s];
				if(--rem[t] == 0){
					available.add(t);
					byClass[classOf[t]].add(t);
				}
			}
		}
		return order;
	}
	
	/** Min-heap of primitive indices. */
	private static final class IntMinHeap{
		private int[] heap;
		private int   size;
		IntMinHeap(int capacity){
			heap = new int[Math.max(4, capacity)];
		}
		boolean isEmpty(){ return size == 0; }
		void add(int value){
			if(size == heap.length){
				heap = Arrays.copyOf(heap, heap.length*2);
			}
			int i = size++;
			heap[i] = value;
			while(i>0){
				int parent = (i - 1)>>>1;
				if(heap[parent]<=heap[i]){
					break;
				}
				int tmp      = heap[parent];
				heap[parent] = heap[i];
				heap[i]      = tmp;
				i            = parent;
			}
		}
		int poll(){
			int result = heap[0];
			int last   = heap[--size];
			if(size>0){
				heap[0] = last;
				int i = 0;
				while(true){
					int l = (i<<1) + 1, r = l + 1, min = i;
					if(l<size && heap[l]<heap[min]){
						min = l;
					}
					if(r<size && heap[r]<heap[min]){
						min = r;
					}
					if(min == i){
						break;
					}
					int tmp  = heap[min];
					heap[min] = heap[i];
					heap[i]   = tmp;
					i         = min;
				}
			}
			return result;
		}
	}
	
	/** Emits one draw set per run of the same class, in the order produced by the scheduler. */
	private void emitSets(int[] order, ClassScan classes){
		int[] classOf = classes.classOf();
		int   n       = order.length;
		for(int i = 0; i<n; ){
			int cls   = classOf[order[i]];
			var first = pending.get(order[i]);
			var set   = newTokenSet(first.type(), first.detail());
			if(first.type() == TokenSet.Meshes.class){
				int end = i + 1;
				while(end<n && classOf[order[end]] == cls){
					end++;
				}
				concatMeshes((TokenSet.Meshes)set.tokens(), order, i, end);
				for(int k = i; k<end; k++){
					pending.get(order[k]).boxes().forEach(set.areas()::add);
				}
				i = end;
			}else{
				for(; i<n && classOf[order[i]] == cls; i++){
					var prim = pending.get(order[i]);
					switch(prim.payload()){
						case MsdfFontRender.StringDraw s -> ((TokenSet.Strings)set.tokens()).add(s);
						case ByteToken t -> ((TokenSet.ByteEvents)set.tokens()).add(t);
						default -> throw new IllegalStateException("unknown payload " + prim.payload());
					}
					prim.boxes().forEach(set.areas()::add);
				}
			}
		}
	}
	
	/**
	 * Concatenates the meshes of one run into a single mesh, in draw order.
	 */
	private void concatMeshes(TokenSet.Meshes into, int[] order, int from, int to){
		if(to - from == 1){
			into.meshes().add((Geometry.IndexedMesh)pending.get(order[from]).payload());
			return;
		}
		int vertSum = 0, indexSum = 0;
		for(int k = from; k<to; k++){
			var m = (Geometry.IndexedMesh)pending.get(order[k]).payload();
			vertSum += m.verts().size();
			indexSum += m.indices().elementSize();
		}
		// start with the index type the concatenated vertex count needs, so no
		// growType promotion (a full buffer recopy) can happen mid append
		var merged = new Geometry.IndexedMesh(new VertexBuilder(vertSum), new IndexBuilder(indexSum, IndexBuilder.findType(vertSum)));
		for(int k = from; k<to; k++){
			merged.add((Geometry.IndexedMesh)pending.get(order[k]).payload());
		}
		into.meshes().add(merged);
	}
	
	/*
	 * ============================ set building for the unmerged path ============================
	 */
	
	private <T extends TokenSet> SpatialToken<T> getTokenSet(Class<T> type){
		return getTokenSet(type, minimumBytePixels);
	}
	private <T extends TokenSet> SpatialToken<T> getTokenSet(Class<T> type, float detail){
		if(!tokens.isEmpty()){
			var last = tokens.getLast();
			if(type.isInstance(last.tokens) && last.minimumBytePixels == detail)
			//noinspection unchecked
			{
				return (SpatialToken<T>)last;
			}
		}
		return newTokenSet(type, detail);
	}
	
	private <T extends TokenSet> SpatialToken<T> newTokenSet(Class<T> type, float detail){
		try{
			T t = type.getConstructor(List.class).newInstance(new ArrayList<>());
			detailLevels.put(t, detail);
			var set = new SpatialToken<>(t, new RectSet(), detail);
			tokens.add(set);
			return set;
		}catch(ReflectiveOperationException e){
			throw new RuntimeException("Failed to instantiate TokenSet", e);
		}
	}
	
	/*
	 * ============================ byte primitive areas ============================
	 */
	
	private List<Rect> computeBytesRects(Iterable<ByteGridRender.DrawRange> ranges, Iterable<ByteGridRender.IOEvent> ioEvents){
		List<Rect> rects = ioRects(ioEvents);
		
		var r = Range.fromInts(
			Iters.from(ranges).map(e -> new Range(e.from(), e.to()))
			     .stream().flatMapToLong(Range::longs).distinct().sorted().mapToInt(e -> (int)e)
		);
		
		var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
		for(Range range : r){
			DrawUtilsVK.fillByteRange(gridSize, mesh, Col.RED, range);
		}
		rects.addAll(quadRects(mesh));
		return rects;
	}
	
	private List<Rect> ioRects(Iterable<ByteGridRender.IOEvent> ioEvents){
		List<Rect> rects = new ArrayList<>();
		for(Range range : Iters.from(ioEvents).map(e -> new Range(e.from(), e.to()))){
			
			var mesh = new Geometry.IndexedMesh(new VertexBuilder(1 + 4*4), new IndexBuilder(1 + 6*4));
			DrawUtilsVK.fillByteRange(gridSize, mesh, Col.RED, range);
			
			for(Rect bb : quadRects(mesh)){
				rects.add(Rect.ofFromTo(bb.x() + gridSize.byteSize()*2/3, bb.y() + gridSize.byteSize()*2/3, bb.xTo(), bb.yTo()));
			}
		}
		return rects;
	}
	
	private List<Rect> rangeRects(Range range){
		var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
		DrawUtilsVK.fillByteRange(gridSize, mesh, Col.RED, range);
		return quadRects(mesh);
	}
	
	private static List<Rect> quadRects(Geometry.IndexedMesh mesh){
		List<Rect> res = new ArrayList<>();
		Iters.range(0, mesh.verts().size(), 4).mapToObj(i -> {
			var min = new Vector2f(mesh.verts().getPos(i));
			var max = new Vector2f(min);
			for(Vector2f point : Iters.rangeMap(i + 1, i + 4, mesh.verts()::getPos)){
				min.min(point);
				max.max(point);
			}
			return Rect.ofFromTo(min, max);
		}).forEach(res::add);
		return res;
	}
	
	public String data(){
		ensureSolved();
		return Iters.from(tokens).map(e -> e.tokens).joinAsStr("\n") + "\nSIZE: " + tokens.size();
	}
	
	public List<Path.PointsLine> paths(int x, int y){
		ensureSolved();
		return Iters.from(tokens).flatMap(e -> {
			if(!(e.tokens instanceof TokenSet.Strings)){
				return List.of();
			}
			var r = new RawRandom(e.tokens.getClass().getName().hashCode() + 1);
			var c = new Col(r);
			
			return e.areas.all().filter(rect -> Rect.ofWH(x, y, 0, 0).isWithin(rect)).map(rect -> {
				
				return new Path.PointsLine(
					List.of(
						new Vector2f(rect.x(), rect.y()),
						new Vector2f(rect.xTo(), rect.y()),
						new Vector2f(rect.xTo(), rect.yTo()),
						new Vector2f(rect.x(), rect.yTo())
					),
					2, c, true, true
				);
			});
		}).toList();
	}
}
