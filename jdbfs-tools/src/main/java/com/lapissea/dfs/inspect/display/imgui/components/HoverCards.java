package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.renderers.MergingPrimitiveBuffer;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.DrawUtilsVK;
import com.lapissea.dfs.logging.Log;
import com.lapissea.dfs.tools.DrawUtils.Range;
import com.lapissea.iterableplus.Iters;
import org.joml.Vector2f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/// Drawing hovered structs as 2.5d cards
final class HoverCards{
	
	private static final class LiftedCard{
		final GridScene.StructCard               card;
		final MultiRendererBuffer.RenderResource resource;
		final MultiRendererBuffer.RenderToken    token;
		
		float rise, targetRise;
		GridScene.StructKey under;
		float               y;
		float               direction = 1;
		
		LiftedCard(GridScene.StructCard card, MultiRendererBuffer.RenderResource resource, MultiRendererBuffer.RenderToken token){
			this.card = card;
			this.resource = resource;
			this.token = token;
		}
	}
	
	private static final float CARD_STEP_CELLS = 0.5F;
	private static final float CARD_EASE_SPEED = 18;
	
	private final Map<GridScene.StructKey, LiftedCard> liftedCards = new HashMap<>();
	
	private Object liftedSceneId;
	private long   lastCardTick;
	private long   cardStackByte = -1;
	
	private List<GridScene.StructCard> wantedStack = List.of();
	private List<GridScene.StructCard> cardStack   = List.of();
	
	private record Preparing(CompletableFuture<LiftedCard> result, AtomicBoolean started){ }
	
	private final Map<GridScene.StructKey, Preparing> preparingCards = new HashMap<>();
	
	private static final int CARD_CACHE_SIZE = 16;
	
	private final LinkedHashMap<GridScene.StructKey, LiftedCard> cachedCards = new LinkedHashMap<>(CARD_CACHE_SIZE, 0.75F, true);
	
	private static final ThreadPoolExecutor CARD_PREPARE_POOL = new ThreadPoolExecutor(
		0, 1,
		5L, TimeUnit.SECONDS,
		new LinkedBlockingQueue<>(),
		Thread.ofPlatform().name("card-preparer-", 1).daemon().factory()
	);
	
	private final MultiRendererBuffer renderer;
	private final Object              uploadGuard;
	private final BooleanSupplier     unloaded;
	
	private boolean                          merge;
	private MultiRendererBuffer.TokenBuilder out;
	
	HoverCards(MultiRendererBuffer renderer, Object uploadGuard, BooleanSupplier unloaded){
		this.renderer = renderer;
		this.uploadGuard = uploadGuard;
		this.unloaded = unloaded;
	}
	
	boolean isShowing(){
		return !cardStack.isEmpty();
	}
	
	float render(DeviceGC deviceGC, GridScene scene, long byteIndex, boolean merge, MultiRendererBuffer.TokenBuilder out) throws VulkanCodeException{
		this.merge = merge;
		this.out = out;
		if(liftedSceneId != scene.id){
			for(var lifted : liftedCards.values()){
				deviceGC.destroyLater(lifted.resource);
			}
			for(var cached : cachedCards.values()){
				deviceGC.destroyLater(cached.resource);
			}
			
			liftedCards.clear();
			cachedCards.clear();
			cancelPreparing(deviceGC);
			liftedSceneId = scene.id;
			cardStackByte = -1;
			wantedStack = List.of();
		}
		if(byteIndex != cardStackByte){
			cardStackByte = byteIndex;
			var stack = byteIndex<0? List.<GridScene.StructCard>of() : scene.cardStack(byteIndex);
			wantedStack = stack.size()<2? List.of() : stack;
			dropPreparing(Iters.from(wantedStack).map(GridScene.StructCard::key).toModSet());
		}
		collectPreparing(deviceGC);
		cardStack = readyStack(scene);
		
		long  now  = System.nanoTime();
		float dt   = lastCardTick == 0? 0 : Math.min(0.1F, (now - lastCardTick)/1e9F);
		float ease = 1 - (float)Math.exp(-dt*CARD_EASE_SPEED);
		lastCardTick = now;
		
		var grid = scene.gridSize;
		
		float direction = stackDirection(grid);
		for(var lifted : liftedCards.values()) lifted.targetRise = 0;
		for(int i = 1; i<cardStack.size(); i++){
			var card   = cardStack.get(i);
			var lifted = liftedCards.get(card.key());
			
			lifted.targetRise = 1;
			lifted.direction = direction;
			lifted.under = i>=2? cardStack.get(i - 1).key() : null;
		}
		
		if(!cardStack.isEmpty()) renderCardHole(grid, cardStack.get(0), cardStack.get(1), 0);
		
		float step = CARD_STEP_CELLS*grid.byteSize();
		
		var order = new ArrayList<>(liftedCards.values());
		order.sort(Comparator.comparingInt(l -> l.card.depth()));
		
		float top = 0;
		
		for(var lifted : order){
			lifted.rise += (lifted.targetRise - lifted.rise)*ease;
		}
		
		for(var lifted : order){
			if(lifted.targetRise != 0 || lifted.rise>=0.01F) continue;
			
			boolean carries = false;
			for(var other : liftedCards.values()) carries |= lifted.card.key().equals(other.under);
			if(carries) continue;
			
			liftedCards.remove(lifted.card.key());
			cacheCard(deviceGC, lifted);
		}
		
		for(var lifted : order){
			if(!liftedCards.containsKey(lifted.card.key())) continue;
			
			var   under  = lifted.under == null? null : liftedCards.get(lifted.under);
			float underY = under == null? 0 : under.y;
			float y      = lifted.y = underY - lifted.direction*lifted.rise*step;
			
			var shadow = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
			var shade  = Col.BLACK.a(0.4F*lifted.rise);
			
			for(var range : lifted.card.ranges()){
				DrawUtilsVK.fillByteRange(grid, shadow, shade, range);
			}
			
			var sxy = shadow.verts().getXy();
			for(int i = 0, n = shadow.verts().size(); i<n; i++){
				sxy[i*2 + 1] += underY;
			}
			
			out.renderMesh(shadow);
			out.renderReady(lifted.token.offset(0, y));
			
			int level = cardStack.indexOf(lifted.card);
			if(level != -1 && level + 1<cardStack.size()){
				renderCardHole(grid, lifted.card, cardStack.get(level + 1), y);
			}
			
			float progress = Math.clamp(lifted.rise, 0, 1);
			var   edge     = lifted.card.color().mix(Col.WHITE, 0.4F).a(progress*progress);
			
			for(var range : lifted.card.ranges()){
				outlineByteRange(grid, edge, range, grid.byteSize()/10, new Vector2f(0, y));
			}
			
			if(lifted.targetRise>0) top = y;
		}
		return top;
	}
	
	private List<GridScene.StructCard> readyStack(GridScene scene){
		var stack = wantedStack;
		for(int i = 1; i<stack.size(); i++){
			var card = stack.get(i);
			if(liftedCards.containsKey(card.key())) continue;
			
			var cached = cachedCards.remove(card.key());
			if(cached != null){
				liftedCards.put(card.key(), cached);
				continue;
			}
			
			var preparing = preparingCards.computeIfAbsent(card.key(), k -> prepareCard(scene, card)).result;
			if(preparing.isDone() && !preparing.isCompletedExceptionally()){
				preparingCards.remove(card.key());
				liftedCards.put(card.key(), preparing.join());
				continue;
			}
			// A failed card stays in the map, so it is not retried every frame
			return i<2? List.of() : stack.subList(0, i);
		}
		return stack;
	}
	
	private Preparing prepareCard(GridScene scene, GridScene.StructCard card){
		var result  = new CompletableFuture<LiftedCard>();
		var started = new AtomicBoolean();
		var merge   = this.merge;
		
		CARD_PREPARE_POOL.execute(() -> {
			if(result.isDone()) return;
			started.set(true);
			try{
				synchronized(uploadGuard){
					if(unloaded.getAsBoolean()){
						result.cancel(false);
						return;
					}
					LiftedCard lifted;
					try(var gc = new DeviceGC.BatchGC()){
						lifted = uploadCard(gc, scene, card, merge);
					}
					if(!result.complete(lifted)) lifted.resource.destroy();
				}
			}catch(Throwable e){
				Log.warn("Failed to prepare card {}: {}", card.ranges(), e);
				result.completeExceptionally(e);
			}
		});
		return new Preparing(result, started);
	}
	
	private void dropPreparing(Set<GridScene.StructKey> keep){
		for(var iter = preparingCards.entrySet().iterator(); iter.hasNext(); ){
			var e = iter.next();
			if(keep.contains(e.getKey()) || e.getValue().started.get()) continue;
			
			if(e.getValue().result.cancel(false)){
				iter.remove();
			}
		}
	}
	
	private void collectPreparing(DeviceGC deviceGC){
		var wanted = Iters.from(wantedStack).map(GridScene.StructCard::key).toModSet();
		for(var iter = preparingCards.entrySet().iterator(); iter.hasNext(); ){
			var e      = iter.next();
			var result = e.getValue().result;
			
			if(!result.isDone() || wanted.contains(e.getKey())) continue;
			iter.remove();
			
			if(!result.isCompletedExceptionally()){
				cacheCard(deviceGC, result.join());
			}
		}
	}
	
	private void cancelPreparing(DeviceGC deviceGC){
		for(var preparing : preparingCards.values()){
			var result = preparing.result;
			if(!result.cancel(false) && !result.isCompletedExceptionally()){
				deviceGC.destroyLater(result.join().resource);
			}
		}
		preparingCards.clear();
	}
	
	private void cacheCard(DeviceGC deviceGC, LiftedCard card){
		card.rise = card.targetRise = 0;
		card.under = null;
		cachedCards.put(card.card.key(), card);
		
		while(cachedCards.size()>CARD_CACHE_SIZE){
			var oldest = cachedCards.pollFirstEntry().getValue();
			// It may have been lifted, so it can still be in use by a frame in flight
			deviceGC.destroyLater(oldest.resource);
		}
	}
	
	private float stackDirection(GridUtils.ByteGridSize grid){
		for(int i = 1; i<cardStack.size(); i++){
			long firstRow = Long.MAX_VALUE;
			for(var range : cardStack.get(i).ranges()){
				firstRow = Math.min(firstRow, range.from()/grid.bytesPerRow());
			}
			
			if(firstRow - i*CARD_STEP_CELLS<0) return -1;
		}
		
		return 1;
	}
	
	private void renderCardHole(GridUtils.ByteGridSize grid, GridScene.StructCard owner, GridScene.StructCard child, float y){
		var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
		var fill = cardFill(owner);
		
		for(var range : child.ranges()){
			DrawUtilsVK.fillByteRange(grid, mesh, fill, range);
		}
		
		var xy = mesh.verts().getXy();
		for(int i = 0, n = mesh.verts().size(); i<n; i++){
			xy[i*2 + 1] += y;
		}
		
		out.renderMesh(mesh);
	}
	
	private static Col cardFill(GridScene.StructCard card){
		return new Col(0.09F, 0.10F, 0.14F, 1).mix(card.color().a(1), 0.3F).a(1);
	}
	
	private LiftedCard uploadCard(DeviceGC deviceGC, GridScene scene, GridScene.StructCard card, boolean merge) throws VulkanCodeException{
		var grid    = scene.gridSize;
		var builder = new MultiRendererBuffer.TokenBuilder(renderer.getFontRender(), grid);
		
		var base = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
		for(var range : card.ranges()){
			DrawUtilsVK.fillByteRange(grid, base, cardFill(card), range);
		}
		
		builder.renderMesh(base);
		addWithInline(builder, card);
		
		var merged = new MergingPrimitiveBuffer(renderer.getFontRender(), grid, merge);
		replay(merged, builder);
		merged.finalizeBuffer();
		
		var resource = new MultiRendererBuffer.RenderResource();
		var token    = renderer.upload(resource, merged, deviceGC);
		renderer.recordStrings(token, deviceGC);
		
		return new LiftedCard(card, resource, token);
	}
	
	private static void replay(PrimitiveBuffer dst, PrimitiveBuffer src){
		for(var set : src.tokens()){
			dst.withMinimumBytePixels(src.minimumBytePixels(set), () -> {
				switch(set){
					case PrimitiveBuffer.TokenSet.Meshes(var meshes) -> dst.renderMeshes(meshes);
					case PrimitiveBuffer.TokenSet.Lines(var paths) -> dst.renderLines(paths);
					case PrimitiveBuffer.TokenSet.Strings(var strings) -> dst.renderFont(strings);
					case PrimitiveBuffer.TokenSet.ByteEvents(var bytes) -> {
						for(var b : bytes) dst.renderBytes(b.dataOffset(), b.data(), b.ranges(), b.ioEvents());
					}
					case PrimitiveBuffer.TokenSet.ReadyMulti ignored -> throw new IllegalStateException("Cards do not hold uploaded tokens");
				}
			});
		}
	}
	
	private static void addWithInline(MultiRendererBuffer.TokenBuilder builder, GridScene.StructCard card){
		builder.addAll(card.content());
		for(var child : card.inline()){
			addWithInline(builder, child);
		}
	}
	
	private void outlineByteRange(GridUtils.ByteGridSize gridSize, Col color, Range range, float lineWidth, Vector2f offset){
		List<Path.PointsLine> lines = GridUtils.outlineByteRange(color, gridSize, range, lineWidth);
		for(Path.PointsLine line : lines){
			for(Vector2f point : line.points()){
				point.add(offset);
			}
		}
		out.renderLines(lines);
	}
	
	void unload() throws VulkanCodeException{
		try(var gc = new DeviceGC.BatchGC()){
			cancelPreparing(gc);
		}
		for(var lifted : liftedCards.values()){
			lifted.resource.destroy();
		}
		for(var cached : cachedCards.values()){
			cached.resource.destroy();
		}
		liftedCards.clear();
		cachedCards.clear();
	}
}
