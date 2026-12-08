package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.vk.CommandBuffer;
import com.lapissea.dfs.inspect.display.vk.Flags;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.VulkanResource;
import com.lapissea.dfs.inspect.display.vk.VulkanTexture;
import com.lapissea.dfs.inspect.display.vk.enums.VkFormat;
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
import com.lapissea.dfs.inspect.display.vk.wrap.VkFence;
import com.lapissea.dfs.inspect.display.vk.wrap.VkImageView;
import imgui.type.ImInt;
import org.joml.Vector4f;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public final class BackbufferView{
	
	public interface Painter{
		void paint(DeviceGC deviceGC, CommandBuffer cmdBuffer, Extent2D viewSize) throws VulkanCodeException;
	}
	
	private static class RenderTarget implements VulkanResource{
		private final long          imageID;
		private final VulkanTexture image;
		private final VulkanTexture mssaImage;
		private final VkFence       fence;
		private final CommandBuffer cmdBuffer;
		
		private final FrameBuffer frameBuffer;
		private final RenderPass  renderPass;
		
		private final Instant               creationTime = Instant.now();
		private final TextureRegistry.Scope tScope;
		private       Extent2D              renderArea;
		
		private final DeviceGC.BatchGC onFenceGC = new DeviceGC.BatchGC();
		
		RenderTarget(VulkanCore core, CommandPool cmdPool, TextureRegistry.Scope tScope, int width, int height, VkFormat format, VkSampleCountFlag samples) throws VulkanCodeException{
			this.tScope = tScope;
			image = createTexture(core, width, height, format, Flags.of(VkImageUsageFlag.COLOR_ATTACHMENT, VkImageUsageFlag.SAMPLED), VkSampleCountFlag.N1);
			mssaImage = samples == VkSampleCountFlag.N1? null :
			            createTexture(core, width, height, format, Flags.of(VkImageUsageFlag.TRANSIENT_ATTACHMENT, VkImageUsageFlag.COLOR_ATTACHMENT), samples);
			
			renderPass = core.getRenderPass(format, samples, VkImageLayout.SHADER_READ_ONLY_OPTIMAL, true);
			
			Map<RenderPass.AttachmentSlot, VkImageView> attachments = new HashMap<>();
			attachments.put(RenderPass.AttachmentSlot.RESULT_IMAGE, image.view);
			if(mssaImage != null) attachments.put(RenderPass.AttachmentSlot.MULTISAMPLE_INTERMEDIATE_IMAGE, mssaImage.view);
			frameBuffer = renderPass.createFrameBuffer(attachments, size());
			
			cmdBuffer = cmdPool.createCommandBuffer();
			fence = core.device.createFence(true);
			
			imageID = tScope.registerTextureAsID(image);
		}
		
		VkSampleCountFlag getSamples(){
			return mssaImage == null? VkSampleCountFlag.N1 : mssaImage.image.samples;
		}
		
		CommandBuffer.RenderPassScope beginRenderPass(CommandBuffer buff, Vector4f clearColor){
			return buff.beginRenderPass(renderPass, frameBuffer, renderArea.asRect(), clearColor);
		}
		
		private Extent2D size(){ return image.image.extent.to2D(); }
		
		private static VulkanTexture createTexture(VulkanCore core, int width, int height, VkFormat format, Flags<VkImageUsageFlag> usage, VkSampleCountFlag samples) throws VulkanCodeException{
			var image  = core.device.createImage(width, height, format, usage, samples, 1);
			var memory = image.allocateAndBindRequiredMemory(core.physicalDevice, VkMemoryPropertyFlag.DEVICE_LOCAL);
			var view   = image.createImageView(VkImageViewType.TYPE_2D, image.format, VkImageAspectFlag.COLOR);
			return new VulkanTexture(image, memory, view, core.defaultSampler, false);
		}
		
		private boolean isSizeOptimal(int width, int height){
			var extent = image.image.extent;
			if(extent.equals(width, height, 1)) return true;
			return extent.width>=width && extent.height>=height &&
			       extent.width<=width*1.2 && extent.height<=height*1.2;
		}
		
		@Override
		public void destroy() throws VulkanCodeException{
			onFenceGC.destroyAllNow();
			fence.destroy();
			cmdBuffer.destroy();
			tScope.releaseTexture(DeviceGC.IMMEDIATE, imageID);
			frameBuffer.destroy();
			image.destroy();
			if(mssaImage != null) mssaImage.destroy();
		}
	}
	
	private final CommandPool cmdPool;
	private final VulkanCore  core;
	private final ImInt       sampleEnumIndex;
	private final Vector4f    clearColor;
	
	private RenderTarget renderTarget;
	
	public BackbufferView(VulkanCore core, ImInt sampleEnumIndex, Vector4f clearColor) throws VulkanCodeException{
		this.core = core;
		this.sampleEnumIndex = sampleEnumIndex;
		this.clearColor = clearColor;
		cmdPool = core.device.createCommandPool(core.renderQueueFamily, CommandPool.Type.NORMAL);
	}
	
	public void update(DeviceGC deviceGC, TextureRegistry.Scope tScope, int width, int height, boolean rerender, Painter painter){
		if(renderTarget != null && sampleEnumIndex.get() != renderTarget.getSamples().ordinal()){
			deviceGC.destroyLater(renderTarget);
			renderTarget = null;
		}
		
		if(renderTarget == null || !renderTarget.renderArea.equals(width, height) || rerender){
			drawFB(deviceGC, tScope, width, height, painter);
		}else{
			try{
				if(!renderTarget.onFenceGC.isEmpty() && renderTarget.fence.isSignaled()){
					renderTarget.onFenceGC.destroyAllNow();
				}
			}catch(VulkanCodeException e){
				throw new RuntimeException("Failed to flush unused resources", e);
			}
		}
	}
	
	public long imageID()  { return renderTarget.imageID; }
	public float uvWidth() { return renderTarget.renderArea.width/(float)renderTarget.size().width; }
	public float uvHeight(){ return renderTarget.renderArea.height/(float)renderTarget.size().height; }
	
	private void drawFB(DeviceGC deviceGC, TextureRegistry.Scope tScope, int width, int height, Painter painter){
		ensureImage(deviceGC, tScope, width, height);
		
		try{
			renderTarget.fence.waitReset();
			renderTarget.onFenceGC.destroyAllNow();
			
			var buff = renderTarget.cmdBuffer;
			buff.reset();
			buff.begin();
			
			renderTarget.renderArea = new Extent2D(width, height);
			try(var ignore = renderTarget.beginRenderPass(buff, clearColor)){
				painter.paint(renderTarget.onFenceGC, buff, renderTarget.renderArea);
			}finally{
				buff.end();
			}
			
			core.renderQueue.submit(buff, renderTarget.fence);
		}catch(VulkanCodeException e){
			throw new RuntimeException("Failed to render back-buffer", e);
		}
	}
	
	private void ensureImage(DeviceGC deviceGC, TextureRegistry.Scope tScope, int width, int height){
		if(renderTarget == null || !renderTarget.isSizeOptimal(width, height)){
			recreateImage(deviceGC, tScope, (int)(width*1.1), (int)(height*1.1));
		}else{
			var now          = Instant.now();
			var recentResize = Duration.between(renderTarget.creationTime, now).compareTo(Duration.ofMillis(1000))<0;
			if(!recentResize && !renderTarget.size().equals(width, height)){
				recreateImage(deviceGC, tScope, width, height);
			}
		}
	}
	
	private void recreateImage(DeviceGC deviceGC, TextureRegistry.Scope tScope, int imgWidth, int imgHeight){
		if(renderTarget != null) deviceGC.destroyLater(renderTarget);
		try{
			var samples = VkSampleCountFlag.values()[sampleEnumIndex.get()];
			renderTarget = new RenderTarget(core, cmdPool, tScope, imgWidth, imgHeight, VkFormat.R8G8B8A8_UNORM, samples);
		}catch(VulkanCodeException e){
			throw new RuntimeException("Failed to create images", e);
		}
	}
	
	public void destroy() throws VulkanCodeException{
		if(renderTarget != null) renderTarget.destroy();
		cmdPool.destroy();
	}
}
