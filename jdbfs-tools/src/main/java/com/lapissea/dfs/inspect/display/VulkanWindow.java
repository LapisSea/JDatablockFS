package com.lapissea.dfs.inspect.display;

import com.lapissea.dfs.inspect.display.renderers.ImGUIRenderer;
import com.lapissea.dfs.inspect.display.vk.CommandBuffer;
import com.lapissea.dfs.inspect.display.vk.Flags;
import com.lapissea.dfs.inspect.display.vk.VKCalls;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.VulkanTexture;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageAspectFlag;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageLayout;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageUsageFlag;
import com.lapissea.dfs.inspect.display.vk.enums.VkImageViewType;
import com.lapissea.dfs.inspect.display.vk.enums.VkMemoryPropertyFlag;
import com.lapissea.dfs.inspect.display.vk.enums.VkSampleCountFlag;
import com.lapissea.dfs.inspect.display.vk.wrap.CommandPool;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.inspect.display.vk.wrap.FrameBuffer;
import com.lapissea.dfs.inspect.display.vk.wrap.RenderPass;
import com.lapissea.dfs.inspect.display.vk.wrap.Surface;
import com.lapissea.dfs.inspect.display.vk.wrap.Swapchain;
import com.lapissea.dfs.inspect.display.vk.wrap.VkImageView;
import com.lapissea.dfs.inspect.display.vk.wrap.VulkanQueue;
import com.lapissea.glfw.GlfwWindow;
import com.lapissea.iterableplus.Iters;
import org.joml.Matrix3x2f;
import org.lwjgl.glfw.GLFW;

import java.util.function.Consumer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.lapissea.dfs.inspect.display.VUtils.createVulkanIcon;

public class VulkanWindow implements AutoCloseable{
	
	private final VulkanCore core;
	
	private final GlfwWindow window;
	
	private final Surface surface;
	
	public Swapchain           swapchain;
	public List<VulkanTexture> mssaImages;
	
	private List<FrameBuffer> frameBuffers;
	private RenderPass        surfaceRenderPass;
	
	public final Matrix3x2f projectionMatrix2D = new Matrix3x2f();
	
	public final VulkanQueue.SwapSync renderQueue;
	
	private final CommandPool         cmdPool;
	public        List<CommandBuffer> graphicsBuffs;
	
	public final List<ImGUIRenderer.RenderResource> imguiResource
		= Iters.rangeMap(0, VulkanCore.MAX_IN_FLIGHT_FRAMES, i -> new ImGUIRenderer.RenderResource()).toList();
	
	public final DeviceGC.FrameGC frameGC;
	
	public VulkanWindow(VulkanCore core, boolean decorated, boolean alwaysOnTop, VkSampleCountFlag renderSamples) throws VulkanCodeException{
		this(core, decorated, alwaysOnTop, renderSamples, w -> { });
	}
	/**
	 * @param configure runs before the window is created, requests made there decide how it is created
	 */
	public VulkanWindow(VulkanCore core, boolean decorated, boolean alwaysOnTop, VkSampleCountFlag renderSamples, Consumer<GlfwWindow> configure) throws VulkanCodeException{
		this.core = core;
		
		window = new GlfwWindow();
		window.setTitle("DFS visual debugger");
		window.setSize(800, 600);
		configure.accept(window);
		
		window.init(i -> i.withVulkan(v -> v.withVersion(VulkanCore.API_VERSION_MAJOR, VulkanCore.API_VERSION_MINOR))
		                  .decorated(decorated)
		                  .alwaysOnTop(alwaysOnTop)
		                  .resizeable(true));
		
		// GLFW window operations must stay on the window thread. Wayland does not support window icons.
		if(GLFW.glfwGetPlatform() != GLFW.GLFW_PLATFORM_WAYLAND){
			window.setIcon(createVulkanIcon(128, 128));
		}
		
		surface = VKCalls.glfwCreateWindowSurface(core.instance, window.getHandle());
		
		createSwapchainContext(renderSamples);
		cmdPool = core.device.createCommandPool(core.renderQueueFamily, CommandPool.Type.NORMAL);
		graphicsBuffs = cmdPool.createCommandBuffers(swapchain.images.size());
		renderQueue = core.renderQueue.withSwap(swapchain.images.size());
		frameGC = new DeviceGC.FrameGC(swapchain.images.size());
	}
	
	public interface FillBuffer{
		void record(VulkanWindow window, int frameID, CommandBuffer buf, FrameBuffer fb) throws VulkanCodeException;
	}
	
	public VulkanQueue.SwapSync.PresentFrame renderQueueNoSwap(FillBuffer fillBuffer) throws VulkanCodeException{
		var frameID = renderQueue.nextFrame();
		renderQueue.waitForFrameDone(frameID);
		
		frameGC.startNewFrame(frameID);
		
		int swapID;
		try{
			swapID = renderQueue.acquireNextImage(swapchain, frameID);
		}catch(VulkanRecreateSwapchainException rec){
			recreateSwapchainContext();
			swapID = renderQueue.acquireNextImage(swapchain, frameID);
		}
		
		var buf = graphicsBuffs.get(frameID);
		var fb  = frameBuffers.get(swapID);
		
		buf.reset();
		buf.begin();
		fillBuffer.record(this, frameID, buf, fb);
		buf.end();
		
		renderQueue.submitFrame(buf, frameID, swapID);
		return renderQueue.makePresentFrame(this, swapID);
	}
	
	public void recreateSwapchainContext() throws VulkanCodeException{
		recreateSwapchainContext(getRenderTargetSampleCount());
	}
	public void recreateSwapchainContext(VkSampleCountFlag renderSamples) throws VulkanCodeException{
		core.device.waitIdle();
		if(swapchain != null){
			destroySwapchainContext(false);
		}
		createSwapchainContext(renderSamples);
		
		if(swapchain != null && swapchain.images.size() != graphicsBuffs.size()){
			graphicsBuffs.forEach(CommandBuffer::destroy);
			graphicsBuffs = cmdPool.createCommandBuffers(swapchain.images.size());
		}
	}
	
	public VkSampleCountFlag getRenderTargetSampleCount(){
		return mssaImages == null? VkSampleCountFlag.N1 : mssaImages.getFirst().image.samples;
	}
	
	
	private void destroySwapchainContext(boolean destroySwapchain) throws VulkanCodeException{
		try{
			renderQueue.resetSync();
		}catch(VulkanCodeException e){ e.printStackTrace(); }
		
		frameGC.destroyAllNow();
		
		frameBuffers.forEach(FrameBuffer::destroy);
		if(mssaImages != null) mssaImages.forEach(VulkanTexture::destroy);
		if(destroySwapchain) swapchain.destroy();
	}
	
	private void createSwapchainContext(VkSampleCountFlag renderSamples) throws VulkanCodeException{
		var device = core.device;
		
		var oldSwapchain = swapchain;
		swapchain = device.createSwapchain(oldSwapchain, surface, core.preferredPresentMode, VulkanCore.PREFERRED_SWAPCHAIN_FORMATS, new Extent2D(window.size()));
		if(oldSwapchain != null) oldSwapchain.destroy();
		if(swapchain == null){
			return;
		}
		if(renderSamples != VkSampleCountFlag.N1){
			var images = new ArrayList<VulkanTexture>(swapchain.images.size());
			for(int i = 0; i<swapchain.images.size(); i++){
				var image = device.createImage(swapchain.extent.width, swapchain.extent.height, swapchain.formatColor.format,
				                               Flags.of(VkImageUsageFlag.TRANSIENT_ATTACHMENT, VkImageUsageFlag.COLOR_ATTACHMENT),
				                               renderSamples, 1);
				
				var memory = image.allocateAndBindRequiredMemory(device.physicalDevice, VkMemoryPropertyFlag.DEVICE_LOCAL);
				
				var view = image.createImageView(VkImageViewType.TYPE_2D, image.format, VkImageAspectFlag.COLOR);
				
				images.add(new VulkanTexture(image, memory, view, null, false));
			}
			mssaImages = List.copyOf(images);
		}else{
			mssaImages = null;
		}
		
		surfaceRenderPass = core.getRenderPass(swapchain.formatColor.format, getRenderTargetSampleCount(), VkImageLayout.PRESENT_SRC_KHR, false);
		frameBuffers = createFrameBuffers();
		
		var e = swapchain.extent;
		
		projectionMatrix2D.identity()
		                  .translate(-1, -1)
		                  .scale(2F/e.width, 2F/e.height);
	}
	
	private List<FrameBuffer> createFrameBuffers() throws VulkanCodeException{
		var fbs = new ArrayList<FrameBuffer>(swapchain.imageViews.size());
		for(int i = 0; i<swapchain.imageViews.size(); i++){
			Map<RenderPass.AttachmentSlot, VkImageView> attachments = new HashMap<>();
			attachments.put(RenderPass.AttachmentSlot.RESULT_IMAGE, swapchain.imageViews.get(i));
			if(mssaImages != null) attachments.put(RenderPass.AttachmentSlot.MULTISAMPLE_INTERMEDIATE_IMAGE, mssaImages.get(i).view);
			fbs.add(getSurfaceRenderPass().createFrameBuffer(attachments, swapchain.extent));
		}
		return List.copyOf(fbs);
	}
	
	public RenderPass getSurfaceRenderPass(){
		return Objects.requireNonNull(surfaceRenderPass);
	}
	
	public void requestClose(){
		window.requestClose();
	}
	
	public GlfwWindow getGlfwWindow(){ return window; }
	
	public void close() throws VulkanCodeException{
		destroySwapchainContext(true);
		renderQueue.destroy();
		
		for(var renderResource : imguiResource) renderResource.destroy();
		
		graphicsBuffs.forEach(CommandBuffer::destroy);
		cmdPool.destroy();
		
		surface.destroy();
		window.destroy();
	}
	
	/**
	 * Sometimes swapchain will not fire an out of date error. This is the fallback for that
	 */
	public void checkSwapchainSize() throws VulkanCodeException{
		if(swapchain == null){
			return;
		}
		int[] width = {-1}, height = {-1};
		GLFW.glfwGetFramebufferSize(window.getHandle(), width, height);
		if(swapchain.extent.equals(new Extent2D(width[0], height[0]))){
			return;
		}
		recreateSwapchainContext();
	}
	
	@Override
	public int hashCode(){
		return Long.hashCode(window.getHandle());
	}
}
