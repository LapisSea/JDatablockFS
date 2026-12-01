package com.lapissea.dfs.inspect.display.graph;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.VarPool;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.StoragePool;
import com.lapissea.dfs.type.field.fields.RefField;
import com.lapissea.dfs.utils.RawRandom;
import com.lapissea.iterableplus.Iters;
import com.lapissea.util.Rand;
import com.lapissea.util.TextUtil;

import java.awt.Color;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

public final class ObjectGraph{
	public record View(int width, int height, double mouseX, double mouseY, boolean middleDown, boolean rightDown){
		int getWidth()    { return width; }
		int getHeight()   { return height; }
		double getMouseX(){ return mouseX; }
		double getMouseY(){ return mouseY; }
	}
	
	private static final long RELAXATION_BUDGET_NS = 78_000_000L;
	private static final int  SIM_RATE_HZ          = 180;
	private static final int  MAX_STEPS_PER_FRAME  = 12;
	private static final int  JUMP_STEPS           = 10;
	
	private static final int  REBUILD_SOLVES_PER_ADD = 6;
	private static final int  REBUILD_FRAMES         = 120;
	private static final long REBUILD_BUDGET_NS      = 12_000_000L;
	
	private SessionSetView.FrameData pendingFrame = SessionSetView.FrameData.EMPTY;
	private SessionSetView.FrameData processedFrame;
	
	private View      view = new View(800, 600, -10000, -10000, false, false);
	private Throwable error;
	private long      processedFrames;
	private long      relaxationSteps;
	private boolean   settled;
	private boolean   middleWasDown;
	
	private       Bubble             dragged;
	private final Set<ReferenceKey>  activeReferences = new HashSet<>();
	private final Set<IOInstance<?>> activeInline     = Collections.newSetFromMap(new IdentityHashMap<>());
	private       int                scannedNodes;
	private       int                groupedWork;
	private       boolean            truncated;
	private       int                jumpSteps;
	
	public Bubble hoveredEdge;
	
	private record ReferenceKey(long address, Class<?> type){ }
	
	private static final int MAX_NODES           = 10000;
	private static final int MAX_DEPTH           = 128;
	private static final int MAX_RADIUS          = 40;
	private static final int MAX_GROUPED_WORK    = 200_000;
	public static final  int DEFAULT_GROUP_LIMIT = 32;
	
	private int groupLimit = DEFAULT_GROUP_LIMIT;
	
	public int groupLimit(){ return groupLimit; }
	public void setGroupLimit(int limit){
		limit = Math.max(0, limit);
		if(limit == groupLimit) return;
		groupLimit = limit;
		processedFrame = null;
	}
	
	private boolean shouldGroup(int count){
		return groupLimit>0 && count>groupLimit;
	}
	
	public void setFrameData(SessionSetView.FrameData frame){
		pendingFrame = frame;
	}
	public SessionSetView.FrameData processedFrame(){
		return processedFrame;
	}
	
	public Bubble root()          { return root; }
	public List<Bubble> retiring(){ return undead; }
	public Throwable error()      { return error; }
	public boolean truncated()    { return truncated; }
	public long processedFrames() { return processedFrames; }
	public long relaxationSteps() { return relaxationSteps; }
	public float zoom()           { return zoom; }
	public double movement()      { return lastMaxDist; }
	public boolean settled()      { return settled; }
	public Bubble dragged()       { return dragged; }
	
	public void releaseDrag(){
		if(dragged != null) settled = false;
		dragged = null;
		middleWasDown = false;
	}
	public int nodeCount(){ return root.deepChildCount() + 1; }
	
	
	private final ArrayDeque<Bubble> rebuildQueue = new ArrayDeque<>();
	private       int                rebuildPerFrame;
	
	public boolean rebuilding(){ return !rebuildQueue.isEmpty(); }
	
	private boolean frozen;
	
	public boolean frozen(){ return frozen; }
	public void setFrozen(boolean frozen){
		this.frozen = frozen;
		if(!frozen) settled = false;
	}
	
	public void resetLayout(){
		frozen = false;
		
		releaseDrag();
		
		bubbleDeep(root, b -> {
			b.placed = false;
			b.age = 0.001F;
		});
		
		root.placed = true;
		root.x = root.xNew = view.width/2D;
		root.y = root.yNew = view.height/2D;
		
		rebuildQueue.clear();
		rebuildQueue.add(root);
		
		rebuildPerFrame = Math.max(1, Math.ceilDiv(nodeCount(), REBUILD_FRAMES));
		
		zoom = zoomSpeed = 1;
		settled = false;
	}
	
	private void rebuildStep(){
		long start = System.nanoTime();
		
		for(int added = 0; added<rebuildPerFrame && System.nanoTime() - start<REBUILD_BUDGET_NS; ){
			var next = nextToPlace();
			if(next == null) return;
			
			place(next);
			added++;
			
			for(int i = 0; i<REBUILD_SOLVES_PER_ADD; i++){
				relax();
			}
		}
	}
	
	private Bubble nextToPlace(){
		while(!rebuildQueue.isEmpty()){
			var parent = rebuildQueue.peek();
			if(parent != root && !isAttached(parent)){
				rebuildQueue.poll();
				continue;
			}
			
			for(var child : parent.children){
				if(!child.placed) return child;
			}
			
			rebuildQueue.poll();
			rebuildQueue.addAll(parent.children);
		}
		
		return null;
	}
	private static boolean isAttached(Bubble bubble){
		for(var b = bubble; b.parent != null; b = b.parent){
			if(!b.parent.children.contains(b)) return false;
		}
		return true;
	}
	
	private void place(Bubble bubble){
		var parent = bubble.parent;
		double angle = parent.parent == null?
		               Rand.d()*Math.PI*2 :
		               Math.atan2(parent.y - parent.parent.y, parent.x - parent.parent.x) + (Rand.d() - 0.5)*Math.PI*0.8;
		double dist = 20*zoom;
		
		bubble.x = bubble.xNew = parent.x + Math.cos(angle)*dist;
		bubble.y = bubble.yNew = parent.y + Math.sin(angle)*dist;
		bubble.age = 0.001F;
		bubble.placed = true;
	}
	
	private boolean sized;
	
	private void rescale(int oldWidth, int oldHeight, int width, int height){
		double sx = width/(double)oldWidth, sy = height/(double)oldHeight;
		Consumer<Bubble> scale = b -> {
			b.x *= sx;
			b.xNew *= sx;
			b.y *= sy;
			b.yNew *= sy;
		};
		bubbleDeep(root, scale);
		for(var retiring : undead){
			bubbleDeep(retiring, scale);
		}
		
		zoom = Math.max(0.01F, zoom*(float)Math.min(sx, sy));
	}
	
	public void advance(boolean visible, View view, float deltaTime){
		if(!visible || view.width<=0 || view.height<=0) return;
		var previousView = this.view;
		this.view = view;
		
		if(sized && (previousView.width != view.width || previousView.height != view.height)){
			rescale(previousView.width, previousView.height, view.width, view.height);
		}
		
		sized = true;
		if(previousView.width != view.width ||
		   previousView.height != view.height ||
		   previousView.rightDown != view.rightDown ||
		   view.rightDown && (previousView.mouseX != view.mouseX || previousView.mouseY != view.mouseY)){
			settled = false;
		}
		
		if(processedFrame != pendingFrame){
			processedFrame = pendingFrame;
			processedFrames++;
			
			processFrame();
			
			frozen = false;
			jumpSteps += JUMP_STEPS;
			settled = false;
			
			if(dragged != null && !dragged.touched) releaseDrag();
		}
		
		if(view.middleDown && !middleWasDown){
			Bubble[] nearest  = {null};
			double[] distance = {30};
			
			bubbleDeep(root, bubble -> {
				if(!bubble.placed) return;
				
				double d = distFrom(bubble, view.mouseX, view.mouseY);
				if(d<distance[0]){
					nearest[0] = bubble;
					distance[0] = d;
				}
			});
			
			dragged = nearest[0];
		}
		
		if(!view.middleDown && dragged != null){
			dragged = null;
			settled = false;
		}
		
		middleWasDown = view.middleDown;
		
		if(dragged != null){
			pinDragged();
			settled = false;
		}
		
		if(frozen) return;
		
		if(rebuilding()){
			rebuildStep();
			settled = false;
			return;
		}
		
		if(settled) return;
		
		long start = System.nanoTime();
		int  steps = Math.max(1, Math.min(MAX_STEPS_PER_FRAME, Math.round(Math.min(deltaTime, 0.1F)*SIM_RATE_HZ))) + jumpSteps;
		
		jumpSteps = 0;
		
		for(int i = 0; i<steps; i++){
			relax();
		}
		
		double threshold = 0.005/zoom;
		if(dragged == null && !view.rightDown && undead.isEmpty() && lastMaxDist<threshold*10){
			while((lastMaxDist>threshold || !animationsComplete()) && System.nanoTime() - start<RELAXATION_BUDGET_NS){
				relax();
			}
		}
		
		settled = dragged == null && !view.rightDown && undead.isEmpty() && lastMaxDist<=threshold && animationsComplete();
	}
	
	private boolean animationsComplete(){
		boolean[] complete = {true};
		bubbleDeep(root, b -> { if(b.age<0.99F) complete[0] = false; });
		return complete[0];
	}
	
	private void relax(){
		lastMaxDist = updateWorld();
		relaxationSteps++;
	}
	
	private void pinDragged(){
		if(dragged == null) return;
		dragged.x = dragged.xNew = view.mouseX;
		dragged.y = dragged.yNew = view.mouseY;
	}
	
	private void processFrame(){
		error = null;
		truncated = false;
		scannedNodes = 0;
		groupedWork = 0;
		
		activeReferences.clear();
		activeInline.clear();
		
		bubbleDeep(root, b -> b.touched = false);
		
		try{
			if(pendingFrame.contents().getIOSize() == 0){
				root.val = "No data";
				return;
			}
			
			var cluster = new Cluster(pendingFrame.contents());
			
			if(root.children.isEmpty()){
				root.x = root.xNew = view.width/2D;
				root.y = root.yNew = view.height/2D;
			}
			
			scan(root, cluster, cluster.getFirstChunk().getPtr().getValue(), 0, cluster.rootWalker(null, false).getRoot());
		}catch(Exception e){
			error = e;
		}finally{
			bubbleDeep(root, n -> n.children.removeIf(ref -> {
				if(ref.touched) return false;
				n.byName.remove(ref.refName, ref);
				if(ref.placed){
					undead.add(ref);
					n.retiringChildren++;
				}
				return true;
			}));
			
			activeReferences.clear();
			activeInline.clear();
		}
	}
	
	public record Summary(int size, IntFunction<String> element){ }
	
	public static final class Bubble{
		
		private final List<Bubble>        children = new ArrayList<>();
		private final Map<String, Bubble> byName   = new HashMap<>();
		private       int                 retiringChildren;
		private final Bubble              parent;
		
		private long pos;
		private long offset;
		
		private long  size;
		private Color color;
		
		private final String refName;
		
		public float age = 0.001F;
		
		private boolean touched = true;
		private boolean placed  = true;
		
		
		double x;
		double y;
		private double xNew;
		private double yNew;
		private double step = 1, lastDx, lastDy;
		
		private String  val;
		private int     count = 1;
		private String  label;
		private Summary summary;
		
		public List<Bubble> children(){ return children; }
		public Bubble parent()        { return parent; }
		public double x()             { return x; }
		public double y()             { return y; }
		public long address()         { return pos; }
		public long offset()          { return offset; }
		public long size()            { return size; }
		public float age()            { return age; }
		public boolean placed()       { return placed; }
		public Color color()          { return color; }
		public String name()          { return refName; }
		public String value()         { return val == null? "null" : val; }
		public int count()            { return count; }
		public String label()         { return label != null? label : refName; }
		public Summary summary()      { return summary; }
		
		public float radius(float zoom){
			return (float)Math.min(80, (10 + Math.sqrt(1 + size) + Math.sqrt(value().length())/3)*age*zoom)/2;
		}
		
		public Bubble(Bubble parent, String refName, double x, double y){
			this.parent = parent;
			this.color = new Color(Color.HSBtoRGB(Rand.f(), Rand.f(0.2F) + 0.8F, 0.8F));
			this.refName = refName;
			xNew = this.x = x;
			yNew = this.y = y;
		}
		
		public void setVal(long pos, DataProvider provider, Object val){
			single();
			if(val instanceof IOInstance<?> i) setVal(pos, provider, i);
			else{
				this.val = TextUtil.toString(val);
				pos(pos);
				size = 16;
			}
		}
		
		public void setSummary(long pos, String label, String val, long size, int count, Summary summary){
			this.val = val;
			this.pos = pos;
			var r = new RawRandom(refName.hashCode()*31L + (parent == null? 0 : parent.pos));
			this.color = new Color(Color.HSBtoRGB(r.nextFloat(), (r.nextFloat()*0.2F) + 0.8F, 0.8F));
			this.size = size;
			this.count = count;
			this.label = label;
			this.summary = summary;
		}
		
		void copyOf(Bubble other){
			val = other.val;
			pos = other.pos;
			color = other.color;
			size = other.size;
			offset = other.offset;
			count = other.count;
			summary = other.summary;
			label = other.label().equals(refName)? null : other.label();
		}
		
		private void single(){
			count = 1;
			label = null;
			summary = null;
		}
		
		private void pos(long pos){
			this.pos = pos;
			var r = bubbleRand(this);
			this.color = new Color(Color.HSBtoRGB(r.nextFloat(), (r.nextFloat()*0.2F) + 0.8F, 0.8F));
		}
		
		@SuppressWarnings({"rawtypes", "unchecked"})
		public void setVal(long pos, DataProvider provider, IOInstance<?> val){
			this.val = val == null? "null" : val.toShortString();
			single();
			pos(pos);
			try{
				if(val instanceof IOInstance.Unmanaged u){
					size = u.getPointer().dereference(provider).chainSize();
				}else if(val == null) size = 0;
				else{
					size = StandardStructPipe.sizeOfUnknown(provider, (IOInstance)val, WordSpace.BYTE);
				}
			}catch(Throwable e){
				size = 16;
			}
		}
		
		public Bubble child(List<Bubble> undead, String name){
			var existing = byName.get(name);
			if(existing != null){
				existing.touched = true;
				return existing;
			}
			
			if(retiringChildren>0){
				for(int i = 0; i<undead.size(); i++){
					var b = undead.get(i);
					if(b.parent != this || !b.refName.equals(name)){
						continue;
					}
					
					undead.remove(i);
					
					retiringChildren--;
					b.touched = true;
					
					children.add(b);
					byName.put(name, b);
					
					return b;
				}
			}
			
			var ne = new Bubble(this, name, x + (Rand.d() - 0.5)*10, y + (Rand.d() - 0.5)*10);
			ne.placed = placed;
			
			children.add(ne);
			byName.put(name, ne);
			
			return ne;
		}
		
		public int deepChildCount(){
			int[] c = {-1};
			bubbleDeep(this, __ -> c[0]++);
			return c[0];
		}
		
		public synchronized void moveSafe(double xOff, double yOff){
			xNew += xOff;
			yNew += yOff;
		}
	}
	
	private final Bubble       root        = new Bubble(null, "ROOT", 200, 200);
	private       float        zoom        = 1;
	private       float        zoomSpeed   = 1;
	private final List<Bubble> undead      = new ArrayList<>();
	private       double       lastMaxDist = 0.001F;
	
	private double updateWorld(){
		var maxDist = updateBubbles(root, false);
		
		undead.removeIf(undead -> {
			undead.age -= 0.008;
			bubbleDeep(undead, b -> b.age = undead.age);
			updateBubbles(undead, true);
			if(undead.age>=0) return false;
			if(undead.parent != null) undead.parent.retiringChildren--;
			return true;
		});
		
		updateZoom();
		
		return maxDist;
	}
	
	private void updateZoom(){
		if(root.children.isEmpty()) return;
		if(zoom<6) zoom += 0.001*zoomSpeed;
		zoomSpeed += 0.05;
	}
	
	private static Random bubbleRand(Bubble bubble){
		return new Random(bubble.pos<<5);
	}
	
	private record PosIndex(int x, int y){
		PosIndex(Bubble b, double bucketSize){
			this((int)(b.x/bucketSize), (int)(b.y/bucketSize));
		}
	}
	
	private       int                         baseBucketSize = 128;
	private final List<Bubble>                flatBubbles    = new ArrayList<>();
	private final Map<PosIndex, List<Bubble>> spatialMap     = new HashMap<>();
	
	private double updateBubbles(Bubble root, boolean undead){
		List<Bubble> flatBubbles = undead? new ArrayList<>() : this.flatBubbles;
		
		asFlat(root, flatBubbles);
		
		flatBubbles.forEach(this::attractConnections);
		
		{
			var    d      = view;
			var    width  = d.getWidth();
			var    height = d.getHeight();
			double midX   = width/2D;
			double midY   = height/2D;
			
			var margin = Math.min(width, height)*0.4*zoom;
			var max    = 0.04;
			var pow    = 1.5;
			
			double attractStrength = 2000*Math.min(1, zoom);
			
			for(var b : flatBubbles){
				var xstr = attractStrength/Math.max(max, Math.max(lerpPow(b.xNew, margin, 0, pow), lerpPow(b.xNew, width - margin, width, pow)));
				b.xNew = (b.xNew*(xstr - 1) + midX)/xstr;
				
				var ystr = attractStrength/Math.max(max, Math.max(lerpPow(b.yNew, margin, 0, pow), lerpPow(b.yNew, height - margin, height, pow)));
				b.yNew = (b.yNew*(ystr - 1) + midY)/ystr;
			}
		}
		
		var spMap      = undead? HashMap.<PosIndex, List<Bubble>>newHashMap(flatBubbles.size()) : this.spatialMap;
		var bucketSize = fillSpatialMap(flatBubbles, spMap);
		
		(flatBubbles.size()>64? flatBubbles.parallelStream() : flatBubbles.stream()).forEach(bubble -> pushAppart(bubble, spMap, bucketSize));
		
		if(undead){
			for(Bubble b : flatBubbles){
				var rand = bubbleRand(b);
				var t    = rand.nextDouble()*10 + b.age*10;
				t *= Math.pow(rand.nextDouble(), 2)*2;
				var speed = b.children.isEmpty() && b.parent != null && b.parent.children.isEmpty()? 2 : 1;
				b.xNew += Math.sin(t)*speed;
				b.yNew += Math.cos(t)*speed;
			}
		}
		
		
		if(!undead) flatBubbles.forEach(ObjectGraph::damp);
		
		if(!undead) flatBubbles.forEach(this::snapToView);
		
		if(!undead) pinDragged();
		double maxDistEstimate = flatBubbles.stream().mapToDouble(b -> distFrom(b, b.xNew, b.yNew)).max().orElse(0);
		
		for(Bubble b : flatBubbles){
			b.x = b.xNew;
			b.y = b.yNew;
			if(!undead){
				var speed = 50;
				b.age = (b.age*(speed - 1) + 1)/speed;
			}
		}
		
		flatBubbles.clear();
		return maxDistEstimate;
	}
	
	private static void damp(Bubble b){
		double dx = b.xNew - b.x, dy = b.yNew - b.y;
		
		if(dx*b.lastDx + dy*b.lastDy<0){
			b.step = Math.max(0.05, b.step*0.5);
		}else{
			b.step = Math.min(1, b.step*1.2);
		}
		
		b.xNew = b.x + dx*b.step;
		b.yNew = b.y + dy*b.step;
		
		b.lastDx = dx;
		b.lastDy = dy;
	}
	
	private int fillSpatialMap(List<Bubble> flatBubbles, Map<PosIndex, List<Bubble>> spatialMap){
		spatialMap.values().forEach(List::clear);
		var bucketSize = baseBucketSize;
		
		for(var b : flatBubbles){
			spatialMap.computeIfAbsent(new PosIndex(b, bucketSize), i -> new ArrayList<>()).add(b);
		}
		
		spatialMap.entrySet().removeIf(e -> e.getValue().isEmpty());
		
		var target = 10;
		if(flatBubbles.size()>target*2){
			var avg = flatBubbles.size()/(float)spatialMap.size();
			if(avg>10.5) baseBucketSize--;
			else if(avg<9.5) baseBucketSize++;
			baseBucketSize = Math.max(1, baseBucketSize);
		}
		
		return bucketSize;
	}
	
	private void snapToView(Bubble bubble){
		var d      = view;
		var width  = d.getWidth();
		var height = d.getHeight();
		
		if(bubble.xNew<0) bubble.xNew = Rand.d();
		if(bubble.yNew<0) bubble.yNew = Rand.d();
		if(bubble.xNew>width) bubble.xNew = width - Rand.d();
		if(bubble.yNew>height) bubble.yNew = height - Rand.d();
		
		var margin = Math.min(width, height)*0.1*zoom;
		
		double mul = 0.0015;
		var    pow = 4;
		var    any = true;
		if(bubble.xNew<margin) zoom -= lerpPow(bubble.xNew, margin, 0, pow)*mul;
		else if(bubble.yNew<margin) zoom -= lerpPow(bubble.yNew, margin, 0, pow)*mul;
		else if(bubble.xNew>width - margin) zoom -= lerpPow(bubble.xNew, width - margin, width, pow)*mul;
		else if(bubble.yNew>height - margin) zoom -= lerpPow(bubble.yNew, height - margin, height, pow)*mul;
		else any = false;
		
		if(any){
			zoomSpeed = Math.max(1, zoomSpeed*0.9F);
		}
		if(zoom<0.01) zoom = 0.01F;
	}
	
	private void pushAppart(Bubble bubble, Map<PosIndex, List<Bubble>> spatialMap, float posIndexSize){
		double midDistFac = getMidDistFac(bubble, view)*3 - 0.4;
		
		var nearDist = 200*midDistFac*zoom;
		var margin   = 300*midDistFac*zoom;
		var maxDst   = nearDist + margin;
		var radius   = bubble.radius(zoom);
		
		Consumer<Bubble> c = ref -> {
			if(ref == bubble) return;
			
			var distX = bubble.x - ref.x;
			var distY = bubble.y - ref.y;
			
			var radTotal = radius + ref.radius(zoom);
			if(distX>maxDst + radTotal && distY>maxDst + radTotal) return;
			
			var distSq = distX*distX + distY*distY;
			if(distSq<0.0001){
				push(bubble, ref, (Rand.d() - 0.5)*0.001, (Rand.d() - 0.5)*0.001);
				return;
			}
			var ageFac = Math.pow(Math.min(bubble.age, ref.age), 2);
			
			var dist = Math.sqrt(distSq);
			var gap  = Math.max(1, dist - radTotal);
			
			if(gap<maxDst){
				var fac      = lerpPow(gap, maxDst, nearDist, 2);
				var strength = 50*zoom;
				var xOff     = -(distX/dist)*strength*fac/gap;
				var yOff     = -(distY/dist)*strength*fac/gap;
				push(bubble, ref, xOff*ageFac, yOff*ageFac);
			}
		};
		forNearest(spatialMap, posIndexSize, bubble.x, bubble.y, maxDst + radius + MAX_RADIUS, System.identityHashCode(bubble), c);
	}
	
	private static final int NEAREST_NEIGHBORS = 256;
	
	private static void forNearest(Map<PosIndex, List<Bubble>> spatialMap, float posIndexSize, double xOrigin, double yOrigin, double rad, int seed, Consumer<Bubble> action){
		int cx      = (int)(xOrigin/posIndexSize), cy = (int)(yOrigin/posIndexSize);
		int maxRing = (int)Math.ceil(rad/posIndexSize) + 1;
		
		int visited = 0;
		for(int ring = 0; ring<=maxRing; ring++){
			for(int x = cx - ring; x<=cx + ring; x++){
				// Top and bottom rows of the ring are whole, the sides skip the corners they share with them
				boolean edge = x == cx - ring || x == cx + ring;
				
				for(int y = cy - ring; y<=cy + ring; y += (edge || ring == 0? 1 : ring*2)){
					var bucket = spatialMap.get(new PosIndex(x, y));
					if(bucket == null){
						continue;
					}
					
					int size = bucket.size(), left = Math.max(1, NEAREST_NEIGHBORS - visited);
					
					if(size<=left){
						for(var b : bucket){
							action.accept(b);
						}
						visited += size;
					}else{
						int stride = Math.ceilDiv(size, left);
						for(int i = Math.floorMod(seed, stride); i<size; i += stride){
							action.accept(bucket.get(i));
						}
						visited += left;
					}
				}
			}
			if(visited>=NEAREST_NEIGHBORS) return;
		}
	}
	
	private void attractConnections(Bubble bubble){
		double midDistFac = getMidDistFac(bubble, view);
		
		for(Bubble ref : bubble.children){
			if(!ref.placed) continue;
			var distX = bubble.x - ref.x;
			var distY = bubble.y - ref.y;
			
			var target = 200*midDistFac*zoom + bubble.radius(zoom) + ref.radius(zoom);
			var margin = 100*midDistFac*zoom;
			
			var dstSq = distX*distX + distY*distY;
			if(dstSq<target*target) continue;
			
			var dist = Math.sqrt(dstSq);
			
			var ageFac = Math.pow(Math.min(bubble.age, ref.age), 2);
			
			if(dist>target){
				var diff = dist - target;
				var fac  = Math.min(margin, diff)/margin;
				
				fac /= 5 + Math.max(bubble.children.size(), ref.children.size());
				fac *= diff;
				
				var xOff = (distX*fac)/dist;
				var yOff = (distY*fac)/dist;
				
				push(bubble, ref, xOff*ageFac, yOff*ageFac);
			}
		}
	}
	
	private static double mass(Bubble b){ return 1 + b.children.size(); }
	
	private static void push(Bubble a, Bubble b, double xOff, double yOff){
		double ma    = mass(a), mb = mass(b);
		double total = ma + mb;
		double fa    = 2*mb/total, fb = 2*ma/total;
		
		a.moveSafe(-xOff*fa, -yOff*fa);
		b.moveSafe(xOff*fb, yOff*fb);
	}
	
	@SuppressWarnings({"rawtypes", "unchecked"})
	private <T extends IOInstance<T>> void scanInline(Bubble parent, DataProvider provider, T inst, String path){
		if(activeInline.size()>=MAX_DEPTH){
			truncated = true;
			return;
		}
		if(!activeInline.add(inst)) return;
		
		try{
			var struct = inst.getThisStruct();
			var iter   = makeFieldIterator(inst, struct);
			
			var pool = struct.allocVirtualVarPool(StoragePool.IO);
			while(iter.hasNext()){
				if(scannedNodes>=MAX_NODES){
					truncated = true;
					break;
				}
				var field = iter.next();
				
				if(!(field instanceof RefField<T, Object> refField)){
					if(field.getType() == ChunkPointer.class){
						var    val   = field.get(pool, inst);
						Bubble child = parent.child(undead, path + "." + field.getName());
						scannedNodes++;
						child.setVal(val == null? 0 : ((ChunkPointer)val).getValue(), provider, val);
						continue;
					}
					if(field.typeFlag(IOField.PRIMITIVE_OR_ENUM_FLAG)){
						continue;
					}
					if(field.typeFlag(IOField.HAS_NO_POINTERS_FLAG)){
						continue;
					}
					var val = field.get(pool, inst);
					if(field.typeFlag(IOField.DYNAMIC_FLAG) && val instanceof IOInstance.Unmanaged unmanaged){
						var    ref   = unmanaged.getPointer().getValue();
						Bubble child = parent.child(undead, path + "." + field.getName());
						scan(child, provider, ref, 0, unmanaged);
						continue;
					}
					if(val instanceof IOInstance i) scanInline(parent, provider, i, path + "." + field.getName());
					else scanElements(parent, provider, val, path + "." + field.getName());
					continue;
				}
				
				var val = refField.get(pool, inst);
				if(val != null){
					long ref, refOffset;
					try{
						var reference = refField.getReference(inst);
						ref = reference.getPtr().getValue();
						refOffset = reference.getOffset();
					}catch(IOException ex){
						throw new RuntimeException(ex);
					}
					Bubble child = parent.child(undead, path + "." + refField.getName());
					if(val instanceof IOInstance i) scan(child, provider, ref, refOffset, i);
					else{
						scannedNodes++;
						child.setVal(ref, provider, val);
						child.offset = refOffset;
					}
				}
			}
			
		}finally{ activeInline.remove(inst); }
		
	}
	
	@SuppressWarnings({"rawtypes", "unchecked"})
	private <T extends IOInstance<T>> void scan(Bubble bubble, DataProvider provider, long pos, long offset, T inst){
		if(++scannedNodes>MAX_NODES){
			truncated = true;
			bubble.val = "Node limit reached";
			return;
		}
		bubble.offset = offset;
		var key = new ReferenceKey(pos, inst == null? Void.class : inst.getClass());
		if(activeReferences.contains(key)){
			bubble.pos(pos);
			bubble.val = "Reference cycle to @" + pos;
			return;
		}
		if(activeReferences.size()>=MAX_DEPTH){
			truncated = true;
			return;
		}
		bubble.setVal(pos, provider, inst);
		if(inst == null) return;
		activeReferences.add(key);
		try{
			var struct = inst.getThisStruct();
			var iter   = makeFieldIterator(inst, struct);
			
			var pool = struct.allocVirtualVarPool(StoragePool.IO);
			while(iter.hasNext()){
				if(scannedNodes>=MAX_NODES){
					truncated = true;
					break;
				}
				scanField(bubble, provider, inst, pool, iter.next());
			}
			
			if(inst instanceof IOInstance.Unmanaged.DynamicFields<?> dynamic){
				var elements = Iters.from((Iterable<IOField<T, Object>>)(Object)dynamic.listDynamicUnmanagedFields()).toList();
				
				if(!shouldGroup(elements.size())){
					for(var field : elements){
						if(scannedNodes>=MAX_NODES){
							truncated = true;
							break;
						}
						scanField(bubble, provider, inst, pool, field);
					}
				}else{
					scanGrouped(bubble, provider, inst, pool, elements);
				}
			}
			
		}finally{ activeReferences.remove(key); }
		
	}
	
	@SuppressWarnings({"rawtypes", "unchecked"})
	private <T extends IOInstance<T>> void scanField(Bubble bubble, DataProvider provider, T inst, VarPool<T> pool, IOField<T, Object> field){
		if(!(field instanceof RefField<T, Object> refField)){
			
			if(field.getType() == ChunkPointer.class){
				var    val   = field.get(pool, inst);
				Bubble child = bubble.child(undead, field.getName());
				scannedNodes++;
				child.setVal(val == null? 0 : ((ChunkPointer)val).getValue(), provider, val);
				return;
			}
			
			if(field.typeFlag(IOField.PRIMITIVE_OR_ENUM_FLAG)){
				return;
			}
			
			if(field.typeFlag(IOField.HAS_NO_POINTERS_FLAG)){
				return;
			}
			
			var val = field.get(pool, inst);
			if(field.typeFlag(IOField.DYNAMIC_FLAG) && val instanceof IOInstance.Unmanaged unmanaged){
				var    ref   = unmanaged.getPointer().getValue();
				Bubble child = bubble.child(undead, field.getName());
				scan(child, provider, ref, 0, unmanaged);
				return;
			}
			
			if(val instanceof IOInstance i) scanInline(bubble, provider, i, field.getName());
			else scanElements(bubble, provider, val, field.getName());
			
			return;
		}
		
		var val = refField.get(pool, inst);
		if(val != null){
			long ref, refOffset;
			try{
				var reference = refField.getReference(inst);
				ref = reference.getPtr().getValue();
				refOffset = reference.getOffset();
			}catch(IOException ex){
				throw new RuntimeException(ex);
			}
			
			Bubble child = bubble.child(undead, refField.getName());
			if(val instanceof IOInstance i){
				scan(child, provider, ref, refOffset, i);
			}else{
				scannedNodes++;
				child.setVal(ref, provider, val);
				child.offset = refOffset;
			}
		}
	}
	
	private <T extends IOInstance<T>> void scanGrouped(Bubble bubble, DataProvider provider, T inst, VarPool<T> pool, List<IOField<T, Object>> elements){
		int n      = elements.size();
		int groups = groupLimit;
		for(int g = 0; g<groups; g++){
			int from = (int)((long)n*g/groups), to = (int)((long)n*(g + 1)/groups);
			
			var scratch = new Bubble(null, "", bubble.x, bubble.y);
			int shown   = scannedNodes;
			scannedNodes = 0;
			try{
				for(int i = from; i<to; i++){
					if(scannedNodes>=MAX_NODES || groupedWork + scannedNodes>=MAX_GROUPED_WORK){
						truncated = true;
						break;
					}
					scanField(scratch, provider, inst, pool, elements.get(i));
				}
			}finally{
				groupedWork += scannedNodes;
				scannedNodes = shown;
			}
			
			if(scratch.children.isEmpty()){
				continue;
			}
			
			var group = bubble.child(undead, "group[" + g + "]");
			
			merge(group, scratch.children);
			
			scannedNodes += group.deepChildCount() + 1;
			if(scannedNodes>=MAX_NODES){
				truncated = true;
				return;
			}
		}
	}
	
	private static final Pattern INDEX = Pattern.compile("\\[\\d+]");
	
	private void mergeChildren(Bubble target, Iterable<Bubble> nodes){
		var byName = new LinkedHashMap<String, List<Bubble>>();
		for(var node : nodes){
			byName.computeIfAbsent(INDEX.matcher(node.refName).replaceAll("[*]"), k -> new ArrayList<>()).add(node);
		}
		
		for(var e : byName.entrySet()){
			List<Bubble> list = e.getValue();
			String       name = list.size() == 1? list.getFirst().refName : e.getKey();
			merge(target.child(undead, name), list);
		}
	}
	
	private void merge(Bubble target, List<Bubble> members){
		if(members.size() == 1){
			var only = members.getFirst();
			target.copyOf(only);
			for(var child : only.children){
				merge(target.child(undead, child.refName), List.of(child));
			}
			return;
		}
		
		var  first = members.getFirst();
		long size  = 0;
		var  items = new ArrayList<String>(members.size());
		
		for(var m : members){
			size += m.size;
			items.add(m.label() + ": " + m.value() + " (" + m.size + " bytes)");
		}
		
		var text = first.value() + "\nAnd " + (members.size() - 1) + " more elements...";
		target.setSummary(first.pos, rangeLabel(first.label(), members.getLast().label()), text, size, members.size(), new Summary(items.size(), items::get));
		
		mergeChildren(target, Iters.from(members).flatMap(e -> e.children));
	}
	
	private static final Pattern ONE_INDEX = Pattern.compile("^(.*)\\[(\\d+)](.*)$");
	
	/// Element[1] + Element[4] -> Element[1..4]
	private static String rangeLabel(String first, String last){
		if(first.equals(last)) return first;
		var a = ONE_INDEX.matcher(first);
		var b = ONE_INDEX.matcher(last);
		if(a.matches() && b.matches() && a.group(1).equals(b.group(1)) && a.group(3).equals(b.group(3))){
			return a.group(1) + "[" + a.group(2) + ".." + b.group(2) + "]" + a.group(3);
		}
		return first + " .. " + last;
	}
	
	@SuppressWarnings({"rawtypes", "unchecked"})
	private void scanElements(Bubble parent, DataProvider provider, Object val, String name){
		List<?> values = switch(val){
			case Object[] arr -> Arrays.asList(arr);
			case List<?> list -> list;
			case null, default -> null;
		};
		if(values == null) return;
		
		for(int i = 0; i<values.size(); i++){
			if(scannedNodes>=MAX_NODES){
				truncated = true;
				return;
			}
			
			var element = values.get(i);
			var path    = name + "[" + i + "]";
			
			if(element instanceof IOInstance.Unmanaged u){
				scan(parent.child(undead, path), provider, u.getPointer().getValue(), 0, u);
			}else if(element instanceof IOInstance inst){
				scanInline(parent, provider, inst, path);
			}
		}
	}
	
	@SuppressWarnings({"rawtypes", "unchecked"})
	private <T extends IOInstance<T>> Iterator<IOField<T, Object>> makeFieldIterator(T instance, Struct<T> str){
		var fields = str.getFields();
		if(instance instanceof IOInstance.Unmanaged unmanaged && !(instance instanceof IOInstance.Unmanaged.DynamicFields<?>)){
			return Iters.concat(fields, unmanaged.listUnmanagedFields()).iterator();
		}
		if(instance instanceof IOInstance.Unmanaged<?> unmanaged){
			return (Iterator<IOField<T, Object>>)(Object)Iters.concat(fields, ((Struct.Unmanaged)unmanaged.getThisStruct()).getUnmanagedStaticFields()).iterator();
		}else{
			return (Iterator<IOField<T, Object>>)(Object)fields.iterator();
		}
	}
	
	private static double distFrom(Bubble bubble, double x, double y){
		var dx = bubble.x - x;
		var dy = bubble.y - y;
		return Math.sqrt(dx*dx + dy*dy);
	}
	private static double getMidDistFac(Bubble bubble, View display){
		var min = 0.24;
		if(!display.rightDown) return min;
		
		var x = display.getMouseX();
		var y = display.getMouseY();
		
		var dist = distFrom(bubble, x, y);
		if(bubble.parent != null){
			dist = Math.min(dist, distFrom(bubble.parent, x, y));
		}
		for(Bubble ref : bubble.children){
			if(!ref.placed) continue;
			var dis = distFrom(ref, x, y);
			if(dist>dis) dist = dis;
		}
		
		var radius = Math.min(display.getWidth(), display.getHeight())/2;
		var fac    = (1 - Math.min(1, dist/radius));
		
		var pow = 4;
		
		return Math.max(Math.min(1, Math.pow(fac*1.5, pow)), min);
	}
	
	private static double lerpPow(double val, double min, double max, double power){
		return Math.pow(lerp(val, min, max), power);
	}
	private static double lerp(double val, double min, double max){
		if(min == max) return 0.5;
		if(min>max) return 1 - lerp(val, max, min);
		if(val<min) return 0;
		if(val>max) return 1;
		return (val - min)/(max - min);
	}
	
	private static void bubbleDeep(Bubble root, Consumer<Bubble> action){
		action.accept(root);
		for(Bubble child : root.children){
			bubbleDeep(child, action);
		}
	}
	private void asFlat(Bubble root, List<Bubble> dest){
		List<Bubble> layer = new ArrayList<>();
		List<Bubble> next  = new ArrayList<>();
		layer.add(root);
		while(!layer.isEmpty()){
			dest.addAll(layer);
			for(Bubble bubble : layer){
				for(var child : bubble.children) if(child.placed) next.add(child);
			}
			layer.clear();
			var tmp = layer;
			layer = next;
			next = tmp;
		}
	}
}
