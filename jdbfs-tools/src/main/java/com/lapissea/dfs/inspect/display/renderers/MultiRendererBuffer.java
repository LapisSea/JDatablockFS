package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.grid.GridCamera;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.grid.RectSet;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer.TokenSet;
import com.lapissea.dfs.inspect.display.vk.CommandBuffer;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.VulkanResource;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.util.NotImplementedException;
import org.joml.Matrix3x2f;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

public class MultiRendererBuffer implements VulkanResource{
	
	/**
	 * Submitted GPU work; elements inside surviving batches can still be clipped by the viewport.
	 */
	public static final class DrawStats{
		public long totalBatches, drawnBatches, totalCalls, drawnCalls;
		public long totalBytes, drawnBytes, totalTriangles, drawnTriangles, totalText, drawnText;
		public long lazyText, lazyTextBatches;
		public void record(Renderer.RenderToken token, boolean drawn){
			if(token instanceof RenderToken nested){
				for(var draw : nested.data) record(draw.token, drawn);
				return;
			}
			if(token instanceof OffsetToken offset){
				record(offset.token, drawn);
				return;
			}
			long calls, bytes = 0, triangles = 0, text = 0;
			switch(token){
				case ByteGridRender.RenderToken t -> {
					calls = t.drawCount();
					bytes = t.byteInstances();
				}
				case IndexedMeshRenderer.RToken t -> {
					calls = 1;
					triangles = t.indexCount()/3;
				}
				case MsdfFontRender.RenderToken t -> {
					calls = t.drawCount;
					text = t.textInstances;
				}
				case DeferredStrings t -> {
					calls = t.recorded != null? t.recorded.drawCount : 1;
					text = t.strings.size();
					if(t.recorded == null){
						lazyText += t.strings.size();
						lazyTextBatches++;
					}
				}
				default -> throw new NotImplementedException(token.getClass().getName());
			}
			totalBatches++;
			totalCalls += calls;
			totalBytes += bytes;
			totalTriangles += triangles;
			totalText += text;
			if(drawn){
				drawnBatches++;
				drawnCalls += calls;
				drawnBytes += bytes;
				drawnTriangles += triangles;
				drawnText += text;
			}
		}
	}
	
	public static final class TokenBuilder implements PrimitiveBuffer{
		private final List<TokenSet>                   tokens;
		private final FontRednerer                     fontRednerer;
		private       float                            minimumBytePixels;
		private final IdentityHashMap<TokenSet, Float> detailLevels = new IdentityHashMap<>();
		@Override
		public void withMinimumBytePixels(float minimum, Runnable render){
			float previous = minimumBytePixels;
			minimumBytePixels = Math.max(previous, minimum);
			try{ render.run(); }finally{ minimumBytePixels = previous; }
		}
		@Override
		public float minimumBytePixels(TokenSet tokens){ return detailLevels.getOrDefault(tokens, 0F); }
		
		/**
		 * Zero when strings are not in grid space, so they are not culled by their size.
		 */
		private final float byteSize;
		
		public TokenBuilder(FontRednerer fontRednerer){ this(new ArrayList<>(), fontRednerer); }
		public TokenBuilder(List<TokenSet> tokens, FontRednerer fontRednerer){ this(tokens, fontRednerer, 0); }
		public TokenBuilder(FontRednerer fontRednerer, GridUtils.ByteGridSize gridSize){ this(new ArrayList<>(), fontRednerer, gridSize.byteSize()); }
		private TokenBuilder(List<TokenSet> tokens, FontRednerer fontRednerer, float byteSize){
			this.tokens = tokens;
			this.fontRednerer = fontRednerer;
			this.byteSize = byteSize;
		}
		
		private <T extends TokenSet> T getTokenSet(Class<T> type){
			return getTokenSet(type, minimumBytePixels);
		}
		private <T extends TokenSet> T getTokenSet(Class<T> type, float detail){
			if(!tokens.isEmpty()){
				var last = tokens.getLast();
				//noinspection unchecked
				if(type.isInstance(last) && minimumBytePixels(last) == detail) return (T)last;
			}
			var tokenSet = newTokenSet(type, detail);
			tokens.add(tokenSet);
			return tokenSet;
		}
		
		private <T extends TokenSet> T newTokenSet(Class<T> type, float detail){
			// Every struct of a scene records its own card, reflection here was a large part of the build.
			TokenSet token;
			if(type == TokenSet.Meshes.class) token = new TokenSet.Meshes(new ArrayList<>());
			else if(type == TokenSet.Lines.class) token = new TokenSet.Lines(new ArrayList<>());
			else if(type == TokenSet.Strings.class) token = new TokenSet.Strings(new ArrayList<>());
			else if(type == TokenSet.ByteEvents.class) token = new TokenSet.ByteEvents(new ArrayList<>());
			else if(type == TokenSet.ReadyMulti.class) token = new TokenSet.ReadyMulti(new ArrayList<>());
			else throw new IllegalArgumentException("Unknown token set " + type.getName());
			detailLevels.put(token, detail);
			return type.cast(token);
		}
		@Override
		public FontRednerer getFontRender(){
			return fontRednerer;
		}
		@Override
		public void renderMeshes(List<Geometry.IndexedMesh> meshes){
			if(meshes.isEmpty()) return;
			getTokenSet(TokenSet.Meshes.class).add(meshes);
		}
		@Override
		public void renderLines(List<? extends Path> paths){
			if(paths.isEmpty()) return;
			getTokenSet(TokenSet.Lines.class).add(paths);
		}
		@Override
		public void renderFont(List<MsdfFontRender.StringDraw> strings){
			if(strings.isEmpty()) return;
			if(byteSize<=0){
				getTokenSet(TokenSet.Strings.class).add(strings);
				return;
			}
			for(var s : strings){
				getTokenSet(TokenSet.Strings.class, Math.max(minimumBytePixels, MsdfFontRender.minimumBytePixels(s, byteSize))).add(s);
			}
		}
		@Override
		public void renderBytes(long dataOffset, byte[] data, Iterable<ByteGridRender.DrawRange> ranges, Iterable<ByteGridRender.IOEvent> ioEvents){
			getTokenSet(TokenSet.ByteEvents.class).add(dataOffset, data, ranges, ioEvents);
		}
		
		public void add(Iterable<TokenSet> tokens) throws VulkanCodeException{
			if(tokens instanceof Collection<TokenSet> coll){
				this.tokens.addAll(coll);
			}else{
				for(TokenSet token : tokens){
					this.tokens.add(token);
				}
			}
		}
		
		public void renderReady(MultiRendererBuffer.RenderToken token){
			getTokenSet(TokenSet.ReadyMulti.class).add(token);
		}
		
		/**
		 * Draws everything another buffer recorded, keeping the detail level of each of its sets.
		 */
		public void addAll(PrimitiveBuffer source){
			for(var set : source.tokens()){
				withMinimumBytePixels(source.minimumBytePixels(set), () -> {
					switch(set){
						case TokenSet.Meshes(var meshes) -> renderMeshes(meshes);
						case TokenSet.Lines(var paths) -> renderLines(paths);
						case TokenSet.Strings(var strings) -> renderFont(strings);
						case TokenSet.ByteEvents(var bytes) -> {
							for(var b : bytes) renderBytes(b.dataOffset(), b.data(), b.ranges(), b.ioEvents());
						}
						case TokenSet.ReadyMulti(var ready) -> {
							for(var r : ready) renderReady(r);
						}
					}
				});
			}
		}
		
		@Override
		public int tokenCount(){
			return tokens.size();
		}
		@Override
		public Iterable<TokenSet> tokens(){
			return tokens;
		}
	}
	
	public static final class RenderToken implements Renderer.RenderToken{
		private record Draw(Renderer.RenderToken token, RectSet bounds, float minimumBytePixels){ }
		
		private final List<Draw> data;
		private RenderToken(List<Draw> data){
			this.data = data;
		}
		
		/**
		 * @return this token drawn moved by a grid space offset, everything in it moves together, byte cells included
		 */
		public RenderToken offset(float x, float y){
			return new RenderToken(List.of(new Draw(new OffsetToken(this, x, y), null, 0)));
		}
		
		int deferredStringsPending() { return countDeferredStrings(false); }
		int deferredStringsRecorded(){ return countDeferredStrings(true); }
		private int countDeferredStrings(boolean recorded){
			int count = 0;
			for(var draw : data){
				if(draw.token instanceof DeferredStrings strings){
					if((strings.recorded != null) == recorded) count++;
				}else if(draw.token instanceof RenderToken nested){
					count += nested.countDeferredStrings(recorded);
				}else if(draw.token instanceof OffsetToken offset){
					count += offset.token.countDeferredStrings(recorded);
				}
			}
			return count;
		}
	}
	
	private record OffsetToken(RenderToken token, float x, float y) implements Renderer.RenderToken{ }
	
	private static final class DeferredStrings implements Renderer.RenderToken{
		private final MsdfFontRender.RenderResource   resource;
		private final List<MsdfFontRender.StringDraw> strings;
		private       MsdfFontRender.RenderToken      recorded;
		DeferredStrings(MsdfFontRender.RenderResource resource, List<MsdfFontRender.StringDraw> strings){
			this.resource = resource;
			this.strings = strings;
		}
	}
	
	public static final class RenderResource implements Renderer.ResourceBuffer{
		private final Map<Integer, ByteGridRender.RenderResource> gridResources = new HashMap<>();
		private final Renderer.IndexedMeshBuffer                  indexedRes    = new Renderer.IndexedMeshBuffer();
		private final MsdfFontRender.RenderResource               fontRes       = new MsdfFontRender.RenderResource();
		
		@Override
		public void destroy() throws VulkanCodeException{
			for(var resource : gridResources.values()) resource.destroy();
			gridResources.clear();
			indexedRes.destroy();
			fontRes.destroy();
		}
		@Override
		public void reset(){
			for(var resource : gridResources.values()) resource.reset();
			indexedRes.reset();
			fontRes.reset();
		}
	}
	
	private final MsdfFontRender      fontRender;
	private final ByteGridRender      byteGridRender;
	private final IndexedMeshRenderer indexedRenderer;
	private final LineRenderer        lineRenderer;
	
	public MultiRendererBuffer(VulkanCore core) throws VulkanCodeException{
		fontRender = new MsdfFontRender(core);
		byteGridRender = new ByteGridRender(core);
		indexedRenderer = new IndexedMeshRenderer(core);
		lineRenderer = new LineRenderer(indexedRenderer, false);
	}
	
	public RenderToken upload(RenderResource resource, PrimitiveBuffer data, DeviceGC deviceGC) throws VulkanCodeException{
		List<RenderToken.Draw> rTokens    = new ArrayList<>(data.tokenCount());
		int                    tokenIndex = 0;
		for(TokenSet set : data.tokens()){
			RectSet bounds  = data instanceof MergingPrimitiveBuffer merging? merging.tokens.get(tokenIndex).areas() : null;
			float   minimum = data.minimumBytePixels(set);
			tokenIndex++;
			switch(set){
				case TokenSet.Lines(var paths) -> {
					var token = lineRenderer.record(deviceGC, resource.indexedRes, paths);
					if(token != null) rTokens.add(new RenderToken.Draw(token, bounds, minimum));
				}
				case TokenSet.Strings(var strings) -> {
					if(!strings.isEmpty()){
						rTokens.add(new RenderToken.Draw(new DeferredStrings(resource.fontRes, strings), bounds, minimum));
					}
				}
				case TokenSet.ByteEvents(var tokens) -> {
					for(var chunk : ByteGridChunks.split(tokens)){
						var gridResource = resource.gridResources.computeIfAbsent(chunk.byteOffset(), ignored -> new ByteGridRender.RenderResource());
						var token        = byteGridRender.record(deviceGC, gridResource, chunk.tokens(), chunk.byteOffset());
						if(token != null) rTokens.add(new RenderToken.Draw(token, bounds, minimum));
					}
				}
				case TokenSet.Meshes(var meshes) -> {
					for(Geometry.IndexedMesh mesh : meshes){
						var token = indexedRenderer.record(deviceGC, resource.indexedRes, mesh);
						if(token != null) rTokens.add(new RenderToken.Draw(token, bounds, minimum));
					}
				}
				case TokenSet.ReadyMulti(var buffer) -> {
					for(var buff : buffer){
						for(var draw : buff.data){
							rTokens.add(new RenderToken.Draw(draw.token, draw.bounds, Math.max(minimum, draw.minimumBytePixels)));
						}
					}
				}
			}
		}
		return new RenderToken(rTokens);
	}
	
	/// Records the strings that are otherwise recorded on their first draw, so a token made off the render thread costs it nothing to show
	public void recordStrings(RenderToken token, DeviceGC deviceGC) throws VulkanCodeException{
		for(var draw : token.data){
			switch(draw.token){
				case DeferredStrings lazy -> {
					if(lazy.recorded == null) lazy.recorded = fontRender.record(deviceGC, lazy.resource, lazy.strings);
				}
				case RenderToken nested -> recordStrings(nested, deviceGC);
				case OffsetToken(var nested, var x, var y) -> recordStrings(nested, deviceGC);
				default -> { }
			}
		}
	}
	
	public void submit(GridUtils.ByteGridSize gridSize, Extent2D viewSizeSc, RenderToken rToken, CommandBuffer cmdBuffer, DeviceGC deviceGC) throws VulkanCodeException{
		submit(gridSize, viewSizeSc, rToken, cmdBuffer, GridCamera.View.IDENTITY, null, deviceGC);
	}
	
	public void submit(GridUtils.ByteGridSize gridSize, Extent2D viewSizeSc, RenderToken rToken, CommandBuffer cmdBuffer, GridCamera.View camera, DeviceGC deviceGC) throws VulkanCodeException{
		submit(gridSize, viewSizeSc, rToken, cmdBuffer, camera, null, deviceGC);
	}
	
	public void submit(GridUtils.ByteGridSize gridSize, Extent2D viewSizeSc, RenderToken rToken, CommandBuffer cmdBuffer, GridCamera.View camera, DrawStats stats, DeviceGC deviceGC) throws VulkanCodeException{
		var visible = camera.visibleArea(viewSizeSc);
		var pvm     = viewMatrix(viewSizeSc).translate(camera.x(), camera.y()).scale(camera.scale());
		for(var draw : rToken.data){
			Object renderToken = draw.token;
			boolean shown = detailVisible(draw.minimumBytePixels, gridSize.byteSize(), camera.scale()) &&
			                (draw.bounds == null || draw.bounds.overlaps(visible));
			if(shown && renderToken instanceof ByteGridRender.RenderToken token){
				long firstRow = token.byteOffset()/gridSize.bytesPerRow();
				long lastRow  = ((long)token.byteOffset() + 65535)/gridSize.bytesPerRow();
				shown = (lastRow + 1)*gridSize.byteSize()>=visible.y() && firstRow*gridSize.byteSize()<=visible.yTo();
			}
			// Nested tokens record their own draws when submitted.
			boolean nested = renderToken instanceof RenderToken || renderToken instanceof OffsetToken;
			if(stats != null && (!nested || !shown)) stats.record(draw.token, shown);
			if(!shown) continue;
			switch(renderToken){
				case MsdfFontRender.RenderToken token -> {
					fontRender.submit(viewSizeSc, cmdBuffer, pvm, List.of(token));
				}
				case ByteGridRender.RenderToken token -> {
					byteGridRender.submit(viewSizeSc, cmdBuffer, new Matrix4f().translate(camera.x(), camera.y(), 0).scale(camera.scale()*gridSize.byteSize()), gridSize.bytesPerRow(), List.of(token));
				}
				case IndexedMeshRenderer.RToken token -> {
					indexedRenderer.submit(viewSizeSc, cmdBuffer, pvm, List.of(token));
				}
				case DeferredStrings lazy -> {
					// First time this batch is actually visible: record it now and cache the result.
					if(lazy.recorded == null){
						lazy.recorded = fontRender.record(deviceGC, lazy.resource, lazy.strings);
					}
					if(lazy.recorded != null){
						fontRender.submit(viewSizeSc, cmdBuffer, pvm, List.of(lazy.recorded));
					}
				}
				case MultiRendererBuffer.RenderToken token -> {
					submit(gridSize, viewSizeSc, token, cmdBuffer, camera, stats, deviceGC);
				}
				case OffsetToken(var token, var x, var y) -> {
					var moved = new GridCamera.View(camera.scale(), camera.x() + x*camera.scale(), camera.y() + y*camera.scale());
					submit(gridSize, viewSizeSc, token, cmdBuffer, moved, stats, deviceGC);
				}
				default -> throw new NotImplementedException(renderToken.getClass().getName());
			}
		}
	}
	
	@Override
	public void destroy() throws VulkanCodeException{
		fontRender.destroy();
		byteGridRender.destroy();
		indexedRenderer.destroy();
		lineRenderer.destroy();
	}
	
	static boolean detailVisible(float minimumBytePixels, float byteSize, float zoom){
		return byteSize*zoom>=minimumBytePixels;
	}
	
	public MsdfFontRender getFontRender(){
		return fontRender;
	}
	
	private static Matrix3x2f viewMatrix(Extent2D viewSize){
		return new Matrix3x2f()
			       .translate(-1, -1)
			       .scale(2F/viewSize.width, 2F/viewSize.height);
	}
}
