package com.lapissea.dfs.inspect.display;

import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.imgui.ImHandler;
import com.lapissea.dfs.inspect.display.imgui.components.ByteGridComponent;
import com.lapissea.dfs.inspect.display.imgui.components.ErrorsComponent;
import com.lapissea.dfs.inspect.display.imgui.components.FrameDependenciesComponent;
import com.lapissea.dfs.inspect.display.imgui.components.MessagesComponent;
import com.lapissea.dfs.inspect.display.imgui.components.ObjectGraphComponent;
import com.lapissea.dfs.inspect.display.imgui.components.SettingsUIComponent;
import com.lapissea.dfs.inspect.display.imgui.components.StatsComponent;
import com.lapissea.dfs.inspect.display.renderers.ImGUIRenderer;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.enums.VKPresentMode;
import com.lapissea.dfs.inspect.display.vk.enums.VkSampleCountFlag;
import com.lapissea.dfs.tools.utils.NanoClock;
import com.lapissea.glfw.GlfwKeyboardEvent;
import com.lapissea.util.UtilL;
import imgui.ImGui;
import imgui.type.ImBoolean;
import org.joml.Vector4f;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.lwjgl.glfw.GLFW.glfwPollEvents;

public class VulkanDisplay implements AutoCloseable{
	
	private final VulkanCore core;
	
	public final ImGUIRenderer imGUIRenderer;
	
	private final VulkanWindow window;
	
	private final ImHandler imHandler;
	
	private final ByteGridComponent    byteGridComponent;
	private final ObjectGraphComponent objectGraphComponent;
	
	public volatile boolean forceSessionUpdate;
	
	private volatile SessionSetView      sessionSetView = new SessionSetView.Empty();
	private final    SettingsUIComponent uiSettings;
	
	private final List<MessagesComponent.Message> uiMessages = new ArrayList<>();
	
	private final DisplaySettings settings = new DisplaySettings(Path.of("display-settings.json"));
	
	private final ExecutorService frameLoader = new ThreadPoolExecutor(
		0, 1, 10L, TimeUnit.SECONDS,
		new ArrayBlockingQueue<>(1),
		Thread.ofPlatform().name("frame-loader-", 1).factory(),
		new ThreadPoolExecutor.DiscardOldestPolicy()
	);
	
	private          long        frameRequestSeq;   // render thread only
	private volatile long        lastRequestedSeq;
	private volatile LoadedFrame loadResult;
	
	private record LoadedFrame(long seq, String sessionName, int frame, SessionSetView.FrameData data){ }
	
	public final ImBoolean popOutWindows = new ImBoolean(!System.getProperty("os.name", "").toLowerCase().contains("linux"));
	
	public VulkanDisplay(){
		try{
			settings.bind("display.popOutWindows", popOutWindows);
			NativeLibraries.load();
			GlfwPlatform.select(popOutWindows.get());
			core = new VulkanCore("DFS debugger", VKPresentMode.IMMEDIATE);
			window = createMainWindow();
			
			imGUIRenderer = new ImGUIRenderer(core);
			
			imHandler = new ImHandler(core, window, imGUIRenderer, popOutWindows.get());
			
			uiSettings = new SettingsUIComponent(this);
			uiSettings.bindSettings(settings);
			uiSettings.setMaxSample(core.physicalDevice.samples);
			
			imHandler.addComponent(new StatsComponent(uiSettings.statsLevel));
			imHandler.addComponent(uiSettings);
			objectGraphComponent = new ObjectGraphComponent(core, uiSettings.objectGraphOpen, uiSettings.byteGridSampleEnumIndex);
			imHandler.addComponent(
				byteGridComponent = new ByteGridComponent(core, uiSettings.byteGridOpen, uiSettings, uiMessages, objectGraphComponent)
			);
			objectGraphComponent.bindSettings(settings);
			imHandler.addComponent(objectGraphComponent);
			imHandler.addComponent(new MessagesComponent(uiMessages, "Messages", uiSettings.messagesOpen));
			var errors = new ErrorsComponent(uiSettings.hoveredErrors, uiSettings.errorsOpen);
			errors.bindSettings(settings);
			imHandler.addComponent(errors);
			byteGridComponent.bindSettings(settings);
			imHandler.addComponent(new FrameDependenciesComponent(uiSettings));
		}catch(VulkanCodeException e){
			throw new RuntimeException("Failed to init vulkan display", e);
		}
	}
	
	private final AtomicBoolean viewChanged = new AtomicBoolean();
	public void setSessionSetView(SessionSetView sessionSetView){
		this.sessionSetView = Objects.requireNonNull(sessionSetView);
		viewChanged.set(true);
	}
	public SessionSetView getSessionSetView(){
		return sessionSetView;
	}
	public Optional<SessionSetView.SessionView> getSession(String name){
		return sessionSetView.getSession(name);
	}
	
	private VulkanWindow createMainWindow() throws VulkanCodeException{
		var window = new VulkanWindow(core, true, false, VkSampleCountFlag.N1, w -> {
			w.autoSaveState(Path.of("winRemember.json"));
			if(w.size().isEmpty()) w.setSize(100, 100);
			w.setBorderlessOversize(GLFW.glfwGetPlatform() == GLFW.GLFW_PLATFORM_WIN32);
		});
		
		var win = window.getGlfwWindow();
		win.onKey(GLFW.GLFW_KEY_ESCAPE, GlfwKeyboardEvent.Type.DOWN, e -> window.requestClose());
		
		win.focus();
		return window;
	}
	
	private void render(VulkanWindow window) throws VulkanCodeException{
		if(window.swapchain == null){
			window.recreateSwapchainContext();
			return;
		}
		
		core.pushSwap(window.renderQueueNoSwap((win, frameID, buf, fb) -> {
			var renderPass = win.getSurfaceRenderPass();
			try(var ignore = buf.beginRenderPass(renderPass, fb, win.swapchain.extent.asRect(), new Vector4f(0, 0, 0, 1))){
				imGUIRenderer.submit(win.frameGC, buf, win.imguiResource.get(frameID), ImGui.getMainViewport().getDrawData());
			}
		}));
	}
	
	private volatile boolean closeRequested;
	public void requestClose(){ closeRequested = true; }
	private SessionSetView.FrameData selectedData;
	public void run() throws VulkanCodeException{
		var window = this.window.getGlfwWindow();
		
		var mark = new AtomicBoolean();
		window.onMouseMove(e -> mark.set(true));
		
		if(GLFW.glfwGetPlatform() == GLFW.GLFW_PLATFORM_WAYLAND){
			// Wayland creates the surface role during show() no buffers may be committed before it returns
			window.show();
			this.window.checkSwapchainSize();
			renderBlankFrame();
		}else{
			renderAndSwap();
			window.show();
		}
		
		var lastTime = NanoClock.now();
		while(!closeRequested && !window.shouldClose()){
			glfwPollEvents();
			
			this.window.checkSwapchainSize();
			renderAndSwap();
			
			int fpsLimit = uiSettings.fpsLimit.get();
			if(fpsLimit>0){
				lastTime = fpsSleep(lastTime, fpsLimit, mark);
			}
		}
	}
	
	private static Instant fpsSleep(Instant lastTime, int fpsLimit, AtomicBoolean mark){
		Instant now, releaseTime = lastTime.plus(Duration.ofSeconds(1).dividedBy(fpsLimit));
		while((now = NanoClock.now()).isBefore(releaseTime)){
			if(mark.get()){
				mark.set(false);
				return now;
			}
			var remaning = Duration.between(now, releaseTime).toMillis();
			if(remaning>2){
				glfwPollEvents();
				UtilL.sleep(remaning/2);
			}else{
				Thread.yield();
			}
		}
		return now;
	}
	
	private void renderBlankFrame() throws VulkanCodeException{
		core.pushSwap(this.window.renderQueueNoSwap((win, frameID, buf, fb) -> {
			var rp = win.getSurfaceRenderPass();
			buf.beginRenderPass(rp, fb, win.swapchain.extent.asRect(), new Vector4f(0, 0, 0, 1)).close();
		}));
		core.executeSwaps();
	}
	
	private void renderAndSwap(){
		if(window.swapchain == null || window.getGlfwWindow().size().isEmpty()){
			return;
		}
		
		applyLoadedFrameData();
		boolean changedView   = viewChanged.getAndSet(false);
		boolean changedFrames = sessionSetView.checkPopDirty();
		if(forceSessionUpdate || changedView || changedFrames){
			var session       = getSessionView();
			int previousFrame = uiSettings.currentSessionRange.getCurrentFrame();
			int count         = session.map(SessionSetView.SessionView::frameCount).orElse(0);
			
			uiSettings.clampNavigation(count);
			
			int frame = uiSettings.currentSessionRange.getCurrentFrame();
			if(forceSessionUpdate ||
			   changedView ||
			   uiSettings.lastFrame ||
			   session.isEmpty() ||
			   frame != previousFrame ||
			   changedFrames && frame>=count){
				setFrameData(session, frame);
			}
			forceSessionUpdate = false;
		}
		
		uiMessages.clear();
		settings.tick();
		
		try{
			imHandler.newFrame(window.frameGC);
			
			render(this.window);
			
			ImGui.renderPlatformWindowsDefault();
			
			core.executeSwaps();
			
			if(selectedData != null &&
			   (
				   uiSettings.byteGridOpen.get() && byteGridComponent.displayedFrame() == selectedData ||
				   objectGraphComponent.displayedFrame() == selectedData
			   )
			){
				selectedData.framePresented();
			}
		}catch(Throwable e){
			window.requestClose();
			new RuntimeException("Failed to render... closing", e).printStackTrace();
		}
	}
	
	private void setLastFrameData(){
		var ses = getSessionView();
		setFrameData(ses, ses.map(SessionSetView.SessionView::frameCount).orElse(-1));
	}
	public void setFrameData(Optional<SessionSetView.SessionView> sessionView, int frame){
		if(sessionView.isEmpty()){
			cancelFrameLoad();
			setFrameData0(null, SessionSetView.FrameData.EMPTY);
			return;
		}
		
		var session = sessionView.get();
		if(frame<1 || session.frameCount() == 0){
			cancelFrameLoad();
			setFrameData0(null, SessionSetView.FrameData.EMPTY);
			return;
		}
		uiSettings.currentSessionRange.setCurrentFrame(frame);
		long seq = ++frameRequestSeq;
		lastRequestedSeq = seq;
		String name = session.name();
		
		frameLoader.execute(() -> {
			if(seq != lastRequestedSeq) return;// Superseded by a newer request, don't waste time resolving stale frames
			try{
				loadResult = new LoadedFrame(seq, name, frame, session.getFrameData(frame));
			}catch(Throwable e){
				new RuntimeException("Failed to load frame data: " + name + " " + frame, e).printStackTrace();
			}
		});
	}
	private void cancelFrameLoad(){
		lastRequestedSeq = ++frameRequestSeq;// Invalidates queued and running loads
		loadResult = null;
	}
	
	private void applyLoadedFrameData(){
		var res = loadResult;
		if(res == null) return;
		
		loadResult = null;
		if(res.seq() != lastRequestedSeq || !res.sessionName().equals(uiSettings.currentSessionName.get())) return;
		
		setFrameData0(res.sessionName(), res.data());
		uiSettings.currentSessionRange.setCurrentFrame(res.frame());
	}
	
	public Optional<SessionSetView.SessionView> getSessionView(){
		var sesName = uiSettings.currentSessionName.get();
		var ses     = sessionSetView.getSession(sesName);
		
		if(ses.isEmpty()){
			var defSes = sessionSetView.getAnySession();
			if(defSes.isPresent()){
				ses = defSes;
				uiSettings.selectSession(ses.get().name());
			}
		}
		return ses;
	}
	
	private void setFrameData0(String sessionName, SessionSetView.FrameData data){
		selectedData = data;
		try{
			byteGridComponent.setDisplayData(sessionName, data);
		}catch(IOException e){
			new RuntimeException("Failed to update data", e).printStackTrace();
		}
		objectGraphComponent.setFrameData(data);
		uiSettings.frameStacktrace = data.stacktrace();
		uiSettings.writeIntervalNanos = data.writeIntervalNanos();
	}
	
	@Override
	public void close() throws VulkanCodeException{
		settings.save();
		frameLoader.shutdownNow();
		window.getGlfwWindow().hide();
		
		core.device.waitIdle();
		
		imHandler.close(window.frameGC);
		
		imGUIRenderer.destroy();
		
		window.close();
		core.close();
	}
}
