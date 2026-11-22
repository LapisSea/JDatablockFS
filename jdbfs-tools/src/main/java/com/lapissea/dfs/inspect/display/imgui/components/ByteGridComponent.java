package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.DisplaySettings;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.grid.GridCamera;
import com.lapissea.dfs.inspect.display.grid.GridPresentation;
import com.lapissea.dfs.inspect.display.grid.GridRect;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.grid.RangeMessageSpace;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.renderers.CountingPrimitiveBuffer;
import com.lapissea.dfs.inspect.display.renderers.CutoffPrimitiveBuffer;
import com.lapissea.dfs.inspect.display.renderers.MergingPrimitiveBuffer;
import com.lapissea.dfs.inspect.display.renderers.MsdfFontRender;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.CommandBuffer;
import com.lapissea.dfs.inspect.display.vk.DrawUtilsVK;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.io.content.ContentReader;
import com.lapissea.dfs.logging.Log;
import com.lapissea.dfs.tools.DrawUtils.Range;
import com.lapissea.iterableplus.Match;
import com.lapissea.iterableplus.Match.Some;
import com.lapissea.util.UtilL;
import imgui.ImGui;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;
import imgui.type.ImBoolean;
import org.joml.Vector2f;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public class ByteGridComponent extends BackbufferComponent{
	
	private final MultiRendererBuffer renderer;
	
	private record SceneGpu(Object sceneId, MultiRendererBuffer.RenderResource resource, MultiRendererBuffer.RenderToken token){
		void destroyUnshown(){
			try{
				resource.destroy();
			}catch(VulkanCodeException e){
				Log.warn("Failed to free unshown scene GPU data: {}", e);
			}
		}
	}
	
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
	
	private Object                     liftedSceneId;
	private long                       lastCardTick;
	private long                       cardStackByte = -1;
	private List<GridScene.StructCard> cardStack     = List.of();
	
	private       SceneGpu                        shownGpu;
	private       MultiRendererBuffer.RenderToken staticGpuCall;
	private       SceneGpu                        pendingGpu;
	private final Object                          uploadGuard = new Object();
	private       boolean                         unloaded;
	
	private final MultiRendererBuffer.RenderResource dynamicRes = new MultiRendererBuffer.RenderResource();
	private       MultiRendererBuffer.TokenBuilder   dynamicTokens;
	
	private Object shownSceneId;
	
	private final List<MessagesComponent.Message> messages;
	
	private       SessionSetView.FrameData frameData;
	private final SettingsUIComponent      uiSettings;
	
	private Match<GridUtils.ByteGridSize> lastGridSize      = Match.empty();
	private float                         lastMinBytePixels = -1F;
	
	private static final ThreadPoolExecutor SCENE_BUILD_POOL = new ThreadPoolExecutor(
		0, 3,
		5L, TimeUnit.SECONDS,
		new LinkedBlockingQueue<>(),
		Thread.ofPlatform().name("scene-builder-", 1).factory()
	);
	
	private final GridCamera camera = new GridCamera();
	private       Extent2D   canvas;
	private       float      viewfinderFade;
	private       boolean    viewfinderLeft;
	private       boolean    panning;
	private       boolean    scrubbing;
	private       boolean    scrubDelta;
	private       float      scrubDeltaStartX;
	private       float      scrubPressX;
	private       int        scrubDeltaStartFrame;
	private       boolean    screenOnly;
	private       int        panX, panY;
	
	private final ObjectGraphComponent objectGraph;
	
	private GridScene                scene;
	private GridScene                oldScene;
	private SessionSetView.FrameData displayedFrame;
	private boolean                  currentBuildFlag;
	
	public ByteGridComponent(VulkanCore core, ImBoolean open, SettingsUIComponent uiSettings, List<MessagesComponent.Message> messages, ObjectGraphComponent objectGraph) throws VulkanCodeException{
		super(core, open, uiSettings.byteGridSampleEnumIndex);
		this.uiSettings = uiSettings;
		this.messages = messages;
		this.objectGraph = objectGraph;
		
		clearColor.set(0.4, 0.4, 0.4, 1);
		
		renderer = new MultiRendererBuffer(core);
	}
	
	private record BuiltScene(GridScene scene, SceneGpu gpu){
		void discard(){
			if(gpu != null) gpu.destroyUnshown();
		}
	}
	
	private record BuildTask(
		SessionSetView.FrameData frameData, GridUtils.ByteGridSize gridSize, boolean merge, PrimitiveBuffer.FontRednerer fontRednerer, long cutoff,
		MultiRendererBuffer renderer
	) implements Supplier<BuiltScene>{
		
		@Override
		public BuiltScene get(){
			PrimitiveBuffer buff = new MergingPrimitiveBuffer(fontRednerer, gridSize, merge);
			if(cutoff>0){
				buff = new CutoffPrimitiveBuffer(buff, cutoff);
			}
			var scene = new GridScene(buff, frameData, gridSize);
			try{
				scene.build();
			}catch(IOException e){
				throw new RuntimeException("Failed to build scene", e);
			}
			buff.finalizeBuffer();
			return new BuiltScene(scene, null);
		}
		
		SceneGpu upload(GridScene scene){
			var resource = new MultiRendererBuffer.RenderResource();
			// Temporary stuff can go right away, never used by GPU
			try(var gc = new DeviceGC.BatchGC()){
				return new SceneGpu(scene.id, resource, renderer.upload(resource, scene.buffer, gc));
			}catch(VulkanCodeException|RuntimeException e){
				Log.warn("Scene upload on the builder failed, uploading on the render thread instead: {}", e);
				new SceneGpu(scene.id, resource, null).destroyUnshown();
				return null;
			}
		}
	}
	
	private void clearStaticRenderer(DeviceGC deviceGC){
		if(shownGpu != null) deviceGC.destroyLater(shownGpu.resource);
		shownGpu = null;
		staticGpuCall = null;
		shownSceneId = null;
	}
	
	private synchronized void clearScene(DeviceGC deviceGC){
		oldScene = null;
		scene = null;
		currentBuildFlag = false;
		clearStaticRenderer(deviceGC);
	}
	private synchronized void retireScene(){
		if(scene != null){
			oldScene = scene;
		}
		scene = null;
		currentBuildFlag = false;
	}
	private synchronized void pushScene(BuiltScene built){
		oldScene = null;
		scene = built.scene;
		currentBuildFlag = false;
		
		if(pendingGpu != null){
			pendingGpu.destroyUnshown();
		}
		
		pendingGpu = built.gpu;
	}
	
	private synchronized SceneGpu takePendingGpu(Object sceneId){
		var gpu = pendingGpu;
		if(gpu == null || gpu.sceneId != sceneId) return null;
		
		pendingGpu = null;
		
		return gpu;
	}
	
	public synchronized void setDisplayData(SessionSetView.FrameData src) throws IOException{
		frameData = src;
		retireScene();
	}
	
	@Override
	protected void renderOverlay(int width, int height){
		var session = uiSettings.currentSessionView();
		if(session.isEmpty() || session.get().frameCount()<2){
			scrubbing = false;
			return;
		}
		
		int count = session.get().frameCount();
		int first = uiSettings.currentSessionRange.getStart();
		int last  = uiSettings.currentSessionRange.getEnd(count);
		
		float x = ImGui.getItemRectMinX();
		
		if(ImGui.isItemHovered() && ImGui.isMouseClicked(ImGuiMouseButton.Left)){
			scrubbing = true;
			scrubPressX = ImGui.getMousePosX();
			scrubDelta = ImGui.getIO().getKeyCtrl();
			
			if(scrubDelta){
				scrubDeltaStartX = ImGui.getMousePosX();
				scrubDeltaStartFrame = uiSettings.currentSessionRange.getCurrentFrame();
			}
		}
		
		if(!ImGui.isMouseDown(ImGuiMouseButton.Left)) scrubbing = false;
		
		if(scrubbing){
			if(scrubDelta){
				uiSettings.seekFrame(scrubDeltaStartFrame + (int)((ImGui.getMousePosX() - scrubDeltaStartX)/10F));
			}else if(Math.abs(ImGui.getMousePosX() - scrubPressX)>=10*ImGui.getWindowDpiScale()){
				uiSettings.seekFrame(FrameNavigation.scrub((ImGui.getMousePosX() - x)/Math.max(1, width), first, last));
			}
		}
		
		renderViewfinder(width, height);
	}
	
	private void renderViewfinder(int width, int height){
		var canvas = this.canvas;
		if(canvas == null || width<=0 || height<=0) return;
		
		float dpi   = ImGui.getWindowDpiScale();
		float marg  = 6*dpi;
		float scale = Math.min(Math.min(240*dpi, width*0.4F)/canvas.width, Math.min(160*dpi, height*0.4F)/canvas.height);
		float mw    = canvas.width*scale, mh = canvas.height*scale;
		float y     = ImGui.getItemRectMinY() + marg;
		var   vis   = camera.view().visibleArea(new Extent2D(width, height));
		float dt    = ImGui.getIO().getDeltaTime();
		
		boolean matches = Math.abs(vis.x())<0.5 && Math.abs(vis.y())<0.5 && Math.abs(vis.xTo() - canvas.width)<0.5 && Math.abs(vis.yTo() - canvas.height)<0.5;
		
		viewfinderFade += ((matches? 0F : 1F) - viewfinderFade)*Math.min(1F, dt*10F);
		
		if(viewfinderFade<0.01F) return;
		
		var     mouse      = ImGui.getMousePos();
		float   near       = 24*dpi;
		float   rightX     = ImGui.getItemRectMaxX() - marg - mw, leftX = ImGui.getItemRectMinX() + marg;
		boolean closeRight = mouse.x>rightX - near && mouse.x<rightX + mw + near && mouse.y>y - near && mouse.y<y + mh + near;
		boolean closeLeft  = mouse.x>leftX - near && mouse.x<leftX + mw + near && mouse.y>y - near && mouse.y<y + mh + near;
		if(viewfinderLeft){
			if(!closeLeft && !closeRight) viewfinderLeft = false;
		}else if(closeRight) viewfinderLeft = true;
		
		float x = viewfinderLeft? leftX : rightX;
		
		float fade = viewfinderFade;
		var   draw = ImGui.getWindowDrawList();
		
		draw.addRectFilled(x, y, x + mw, y + mh, ImGui.getColorU32(0F, 0F, 0F, 0.35F*fade));
		draw.addRect(x, y, x + mw, y + mh, ImGui.getColorU32(1F, 1F, 1F, 0.8F*fade), 0, dpi);
		
		float vx0 = x + Math.clamp(vis.x(), 0, canvas.width)*scale,
			vy0 = y + Math.clamp(vis.y(), 0, canvas.height)*scale;
		float vx1 = x + Math.clamp(vis.xTo(), 0, canvas.width)*scale,
			vy1 = y + Math.clamp(vis.yTo(), 0, canvas.height)*scale;
		
		draw.addRect(vx0, vy0, vx1, vy1, ImGui.getColorU32(0.3F, 0.55F, 0.85F, fade), 0, 1.5F*dpi);
	}
	
	@Override
	protected boolean needsRerender(){ return true; }
	
	@Override
	protected void renderBackbuffer(DeviceGC deviceGC, CommandBuffer cmdBuffer, Extent2D viewSize) throws VulkanCodeException{
		
		var sceneSize = canvas != null? canvas : viewSize;
		if(mouseOver()){
			var io = ImGui.getIO();
			if(io.getKeyCtrl() && io.getMouseWheel() != 0) camera.zoom(-io.getMouseWheel(), mouseX(), mouseY(), viewSize, sceneSize);
			if(ImGui.isKeyPressed(ImGuiKey.Equal) || ImGui.isKeyPressed(ImGuiKey.KeypadAdd)){
				camera.zoom(1, mouseX(), mouseY(), viewSize, sceneSize);
			}
			if(ImGui.isKeyPressed(ImGuiKey.Minus) || ImGui.isKeyPressed(ImGuiKey.KeypadSubtract)){
				camera.zoom(-1, mouseX(), mouseY(), viewSize, sceneSize);
			}
			if(ImGui.isKeyPressed(ImGuiKey.R)){
				camera.reset();
				lastGridSize = Match.empty();
			}
			if(ImGui.isMouseClicked(ImGuiMouseButton.Middle)){
				panning = true;
				panX = mouseX();
				panY = mouseY();
			}
			
			var delta = 0;
			if(ImGui.getIO().getMouseWheel()>0) delta--;
			if(ImGui.getIO().getMouseWheel()<0) delta++;
			
			if(delta != 0 && !io.getKeyCtrl()){
				if(sceneSize.height>viewSize.height){
					camera.scroll(io.getMouseWheel()*viewSize.height*0.25, viewSize, sceneSize);
				}else{
					var ses = uiSettings.currentSessionView();
					if(ses.isPresent()){
						uiSettings.stepFrames(delta);
					}
				}
			}
		}
		
		camera.update(viewSize, sceneSize);
		
		if(!ImGui.isMouseDown(ImGuiMouseButton.Middle)) panning = false;
		if(panning){
			camera.pan(mouseX() - panX, mouseY() - panY, viewSize, sceneSize);
			panX = mouseX();
			panY = mouseY();
		}
		
		dynamicTokens = new MultiRendererBuffer.TokenBuilder(renderer.getFontRender());
		
		GridUtils.ByteGridSize size;
		try{
			screenOnly = false;
			size = recordBackbuffer(deviceGC, viewSize, cmdBuffer);
		}catch(IOException e){
			throw new RuntimeException(e);
		}
		
		var rToken = renderer.upload(dynamicRes, dynamicTokens, deviceGC);
		
		drawStats = showDrawCounts.get() && !screenOnly? new MultiRendererBuffer.DrawStats() : null;
		renderer.submit(size, viewSize, rToken, cmdBuffer, screenOnly? GridCamera.View.IDENTITY : camera.view(), drawStats, deviceGC);
		displayedFrame = !screenOnly && scene != null && shownSceneId == scene.id? scene.frameData : null;
	}
	
	private final ImBoolean                     showDrawCounts = new ImBoolean();
	private       MultiRendererBuffer.DrawStats drawStats;
	private final ImBoolean                     merge          = new ImBoolean(true), showBoundingBoxes = new ImBoolean();
	private final long[] cutoff = new long[1], cutoffMax = new long[1];
	
	private void gridDebugUI(GridUtils.ByteGridSize gridSize){
		ImGui.text(String.format(Locale.ROOT, "Zoom: %.1fx | Ctrl+wheel / +/-: zoom | Middle drag: pan | R: fit | Wheel: scroll canvas when overflowing, else step frames", camera.view().scale()));
		ImGui.checkbox("Show bounding boxes", showBoundingBoxes);
		ImGui.checkbox("Show draw counts", showDrawCounts);
		
		if(showDrawCounts.get() && drawStats != null){
			var stats = drawStats;
			
			ImGui.text("Drawn / total (before culling):");
			ImGui.text("Batches: " + stats.drawnBatches + " / " + stats.totalBatches + " | Culled: " + (stats.totalBatches - stats.drawnBatches));
			ImGui.text("Draw calls: " + stats.drawnCalls + " / " + stats.totalCalls);
			ImGui.text("Byte instances: " + stats.drawnBytes + " / " + stats.totalBytes);
			ImGui.text("Mesh triangles: " + stats.drawnTriangles + " / " + stats.totalTriangles);
			ImGui.text("Text instances: " + stats.drawnText + " / " + stats.totalText);
			ImGui.text("Lazy strings (not on GPU yet): " + stats.lazyText + " in " + stats.lazyTextBatches + " batch" + (stats.lazyTextBatches == 1? "" : "es"));
			ImGui.textWrapped("Last rendered frame. Includes hover/debug overlays; excludes the background. Surviving batches may contain clipped elements.");
		}
		
		if(ImGui.checkbox("Merge draw calls", merge)){
			retireScene();
		}
		
		if(ImGui.button("Invalidate scene")){
			retireScene();
		}
		
		if(ImGui.button("Measure max elements")){
			var buff = new CountingPrimitiveBuffer(renderer.getFontRender());
			try{
				new GridScene(buff, frameData, gridSize).build();
			}catch(Throwable e){
				e.printStackTrace();
			}
			cutoffMax[0] = buff.getCount();
		}
		
		if(ImGui.dragScalar("Element count cutoff", this.cutoff, 0.2F/ImGui.getWindowDpiScale(), -1, cutoffMax[0])){
			retireScene();
		}
		if(ImGui.sliderScalar("#eCOff", this.cutoff, -1, cutoffMax[0])){
			retireScene();
		}
	}
	
	public void bindSettings(DisplaySettings settings){
		settings.bind("gridDebug.showBoundingBoxes", showBoundingBoxes);
		settings.bind("gridDebug.showDrawCounts", showDrawCounts);
		settings.bind("gridDebug.merge", merge);
	}
	
	protected GridUtils.ByteGridSize recordBackbuffer(DeviceGC deviceGC, Extent2D viewSize, CommandBuffer activeCommandBuffer) throws VulkanCodeException, IOException{
		
		{
			boolean errorMode = false;//TODO should error mode even be used? Bake whole database once instead of at render time?
			var     col       = errorMode? Col.RED.darker() : Col.rgba(0xDB_00_D7_FF);
			
			var background = new MultiRendererBuffer.TokenBuilder(renderer.getFontRender());
			background.renderMesh(GridUtils.backgroundDots(viewSize, col, ImGui.getWindowDpiScale()));
			dynamicRes.reset();
			var token = renderer.upload(dynamicRes, background, deviceGC);
			renderer.submit(new GridUtils.ByteGridSize(1, 1, viewSize), viewSize, token, activeCommandBuffer, deviceGC);
		}
		
		long byteCount = getFrameSize(frameData);
		
		if(byteCount == 0){
			clearScene(deviceGC);
			screenOnly = true;
			renderFullScreenMessage(viewSize, "No data!");
			lastGridSize = Match.empty();
			canvas = viewSize;
			return new GridUtils.ByteGridSize(1, 1, viewSize);
		}
		
		float minBytePixels = Math.max(1F, uiSettings.minBytePixels.get());
		if(minBytePixels != lastMinBytePixels){
			lastGridSize = Match.empty();
			lastMinBytePixels = minBytePixels;
		}
		
		var gridSize = GridUtils.ByteGridSize.compute(viewSize, byteCount, minBytePixels, lastGridSize);
		lastGridSize = Match.of(gridSize);
		canvas = gridSize.canvasSize();
		
		Panels.nestedWindow("Grid debug", () -> gridDebugUI(gridSize));
		
		buildDispatch:
		if(scene == null){
			synchronized(this){
				if(currentBuildFlag) break buildDispatch;
				currentBuildFlag = true;
			}
			if(SCENE_BUILD_POOL.getQueue().size()>3) UtilL.sleep(20);
			var task = new BuildTask(frameData, gridSize, merge.get(), dynamicTokens.getFontRender(), this.cutoff[0], renderer);
			var lock = this;
			SCENE_BUILD_POOL.execute(() -> {
				synchronized(lock){
					if(task.frameData != frameData){
						return;
					}
				}
				var scene = task.get().scene;
				synchronized(uploadGuard){
					if(unloaded) return;
					var built = new BuiltScene(scene, task.upload(scene));
					synchronized(lock){
						var sceneCurrent = this.scene != null? this.scene : oldScene;
						if(sceneCurrent != null && built.scene.createTime.isBefore(sceneCurrent.createTime)){
							built.discard();
							return;
						}
						pushScene(built);
						if(task.frameData != frameData){
							retireScene();
						}
					}
				}
			});
		}
		
		if(scene == null && oldScene == null){
			clearStaticRenderer(deviceGC);
			screenOnly = true;
			renderFullScreenMessage(viewSize, "Data building...");
			canvas = viewSize;
			return new GridUtils.ByteGridSize(1, 1, viewSize);
		}
		
		boolean   oldData = false;
		GridScene scene;
		if(this.scene != null){
			scene = this.scene;
			if(!gridSize.equals(scene.gridSize)){
				retireScene();
			}
		}else{
			scene = oldScene;
			oldData = true;
		}
		
		if(shownSceneId != scene.id){
			uiSettings.hoveredErrors.clear();
			var gpu = takePendingGpu(scene.id);
			if(gpu == null){
				var resource = new MultiRendererBuffer.RenderResource();
				gpu = new SceneGpu(scene.id, resource, renderer.upload(resource, scene.buffer, deviceGC));
			}
			clearStaticRenderer(deviceGC);
			shownGpu = gpu;
			shownSceneId = scene.id;
			staticGpuCall = gpu.token;
		}
		dynamicTokens.renderReady(staticGpuCall);
		
		var  cameraView = camera.view();
		long p          = mouseOver()? cameraView.byteIndex(scene.gridSize, mouseX(), mouseY(), scene.frameData.contents().getIOSize()) : -1;
		if(p<0) renderCards(deviceGC, scene, -1);
		if(p>=0){
			var hoverRange = Range.fromSize(p, 1);
			var msgs       = scene.messages.collect(p);
			var errors     = scene.errors.collect(p).stream().map(RangeMessageSpace.Message::message).distinct().toList();
			if(!errors.isEmpty() && !errors.equals(uiSettings.hoveredErrors)){
				uiSettings.hoveredErrors.clear();
				uiSettings.hoveredErrors.addAll(errors);
				uiSettings.errorsOpen.set(true);
			}
			GridPresentation.renderHoverFills(dynamicTokens, scene.gridSize, msgs, scene.frameData.contents().getIOSize());
			scene.renderHover(dynamicTokens, p, cameraView.scale());
			float topLift = renderCards(deviceGC, scene, p);
			
			if(cardStack.isEmpty()){
				for(int i = msgs.size() - 1; i>=0; i--){
					var message = msgs.get(i);
					switch(message.hoverEffect()){
						case RangeMessageSpace.HoverEffect.None ignore -> { }
						case RangeMessageSpace.HoverEffect.Outline(Col color, float lineWidth) -> {
							outlineByteRange(scene.gridSize, color, message.range(), lineWidth/cameraView.scale());
						}
						case RangeMessageSpace.HoverEffect.MultiOutline(Col color, float lineWidth, List<Range> ranges) -> {
							for(Range range : ranges){
								outlineByteRange(scene.gridSize, color, range, lineWidth/cameraView.scale());
							}
						}
					}
				}
			}
			
			for(var message : msgs){
				messages.add(new MessagesComponent.Message(message.text(), message.color()));
			}
			
			int b = -1;
			try{
				b = scene.frameData.contents().ioMapAt(p, ContentReader::readUnsignedInt1);
			}catch(IOException ignored){ }
			
			messages.add(new MessagesComponent.Message(scene.byteLocation(p) + ": " + (b == -1? "Unable to read byte" : b + (renderer.getFontRender().canDisplay((char)b)? " = " + (char)b : ""))));
			
			var onTop = new Vector2f(0, topLift);
			
			outlineByteRange(scene.gridSize, Col.BLACK, hoverRange, 3/cameraView.scale(), onTop);
			outlineByteRange(scene.gridSize, Col.WHITE, hoverRange, 1/cameraView.scale(), onTop);
		}
		
		var hoveredEdge = objectGraph.graph().hoveredEdge;
		if(hoveredEdge != null && scene.frameData == objectGraph.graph().processedFrame()){
			for(var bubble = hoveredEdge; bubble != null; bubble = bubble.parent()){
				if(bubble.address()>0){
					scene.renderGraphStruct(dynamicTokens, new GridScene.StructKey(bubble.address(), bubble.offset()), cameraView.scale());
				}
			}
			
			for(var bubble = hoveredEdge; bubble.parent() != null; bubble = bubble.parent()){
				var parent = bubble.parent();
				scene.renderGraphPointer(
					dynamicTokens, new GridScene.StructKey(parent.address(), parent.offset()),
					new GridScene.StructKey(bubble.address(), bubble.offset()), cameraView.scale()
				);
			}
		}
		
		if(showBoundingBoxes.get()){
			dynamicTokens.renderLines(((MergingPrimitiveBuffer)scene.buffer).paths((int)cameraView.sceneX(mouseX()), (int)cameraView.sceneY(mouseY())));
		}
		
		if(oldData){
			dynamicTokens.renderFont(new MsdfFontRender.StringDraw(
				20*ImGui.getWindowDpiScale()/cameraView.scale(),
				Col.BLACK, "Old data...",
				(float)cameraView.sceneX(2), (float)cameraView.sceneY(viewSize.height - 2)
			));
		}
		
		return scene.gridSize;
	}
	
	private float renderCards(DeviceGC deviceGC, GridScene scene, long byteIndex) throws VulkanCodeException{
		if(liftedSceneId != scene.id){
			for(var lifted : liftedCards.values()){
				deviceGC.destroyLater(lifted.resource);
			}
			
			liftedCards.clear();
			liftedSceneId = scene.id;
			cardStackByte = -1;
			cardStack = List.of();
		}
		if(!uiSettings.hoverCards.get()) byteIndex = -1;
		if(byteIndex != cardStackByte){
			cardStackByte = byteIndex;
			var stack = byteIndex<0? List.<GridScene.StructCard>of() : scene.cardStack(byteIndex);
			cardStack = stack.size()<2? List.of() : stack;
		}
		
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
			if(lifted == null) liftedCards.put(card.key(), lifted = uploadCard(deviceGC, scene, card));
			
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
			deviceGC.destroyLater(lifted.resource);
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
			
			dynamicTokens.renderMesh(shadow);
			dynamicTokens.renderReady(lifted.token.offset(0, y));
			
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
		
		dynamicTokens.renderMesh(mesh);
	}
	
	private static Col cardFill(GridScene.StructCard card){
		return new Col(0.09F, 0.10F, 0.14F, 1).mix(card.color().a(1), 0.3F).a(1);
	}
	
	private LiftedCard uploadCard(DeviceGC deviceGC, GridScene scene, GridScene.StructCard card) throws VulkanCodeException{
		var grid    = scene.gridSize;
		var builder = new MultiRendererBuffer.TokenBuilder(renderer.getFontRender(), grid);
		
		var base = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
		for(var range : card.ranges()){
			DrawUtilsVK.fillByteRange(grid, base, cardFill(card), range);
		}
		
		builder.renderMesh(base);
		addWithInline(builder, card);
		
		var resource = new MultiRendererBuffer.RenderResource();
		return new LiftedCard(card, resource, renderer.upload(resource, builder, deviceGC));
	}
	
	private static void addWithInline(MultiRendererBuffer.TokenBuilder builder, GridScene.StructCard card){
		builder.addAll(card.content());
		for(var child : card.inline()){
			addWithInline(builder, child);
		}
	}
	
	private void outlineByteRange(GridUtils.ByteGridSize gridSize, Col color, Range range, float lineWidth){
		outlineByteRange(gridSize, color, range, lineWidth, new Vector2f());
	}
	private void outlineByteRange(GridUtils.ByteGridSize gridSize, Col color, Range range, float lineWidth, Vector2f offset){
		List<Path.PointsLine> lines = GridUtils.outlineByteRange(color, gridSize, range, lineWidth);
		if(!offset.equals(0, 0)){
			for(Path.PointsLine line : lines){
				for(Vector2f point : line.points()){
					point.add(offset);
				}
			}
		}
		dynamicTokens.renderLines(lines);
	}
	
	private void renderFullScreenMessage(Extent2D viewSize, String str){
		int w         = viewSize.width, h = viewSize.height;
		var fontScale = Math.min(h*0.8F, w/(str.length()*0.8F));
		
		if(GridUtils.stringDrawIn(
			dynamicTokens.getFontRender(), str, new GridRect(w, h), Col.LIGHT_GRAY, fontScale, false
		) instanceof Some(var draw)){
			dynamicTokens.renderFont(draw, draw.withOutline(Col.BLACK.a(0.5F), 1.5F));
		}
	}
	
	private static long getFrameSize(SessionSetView.FrameData frameData){
		try{
			return (frameData == null? 0 : frameData.contents().getIOSize());
		}catch(IOException e){
			throw new RuntimeException("Failed to get data size", e);
		}
	}
	
	@Override
	public void unload(TextureRegistry.Scope tScope) throws VulkanCodeException{
		super.unload(tScope);
		
		synchronized(uploadGuard){
			unloaded = true;
			synchronized(this){
				if(pendingGpu != null) pendingGpu.destroyUnshown();
				pendingGpu = null;
			}
		}
		
		if(shownGpu != null) shownGpu.resource.destroy();
		shownGpu = null;
		for(var lifted : liftedCards.values()){
			lifted.resource.destroy();
		}
		
		liftedCards.clear();
		dynamicRes.destroy();
		renderer.destroy();
		shownSceneId = null;
		dynamicTokens = null;
		staticGpuCall = null;
	}
	
	public SessionSetView.FrameData displayedFrame(){
		return displayedFrame;
	}
}
