package com.lapissea.dfs.inspect.display.renderers;
 
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.grid.GridCamera;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.vk.BackedVkBuffer;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.inspect.display.vk.wrap.FrameBuffer;
import com.lapissea.dfs.inspect.display.vk.wrap.RenderPass;
import com.lapissea.dfs.inspect.display.vk.wrap.VkImage;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

import java.nio.ByteBuffer;

/** Shared frame rendering and pixel readback for the merge pixel identity tests. */
final class GpuRenderHarness{
	private GpuRenderHarness(){ }
	
	record Diff(int pixels, int firstPixelIndex, String firstPixelA, String firstPixelB){ }
	
	/** Renders the token with the camera into the image and reads the pixels back. */
	static byte[] render(VulkanCore core, MultiRendererBuffer multi, GridUtils.ByteGridSize grid,
	                     MultiRendererBuffer.RenderToken token, GridCamera.View camera,
	                     RenderPass renderPass, FrameBuffer framebuffer, Extent2D size,
	                     VkImage image, BackedVkBuffer readback, DeviceGC deviceGC) throws Exception{
		var counters = new MultiRendererBuffer.DrawStats();
		core.transientGraphicsBuffs.syncAction(cmd -> {
			try(var ignored = cmd.beginRenderPass(renderPass, framebuffer, size.asRect(), new Vector4f(0.4F, 0.4F, 0.4F, 1))){
				multi.submit(grid, size, token, cmd, camera, counters, deviceGC);
			}
			try(var stack = MemoryStack.stackPush()){
				var rawCommand = new VkCommandBuffer(cmd.handle(), core.device.value);
				var barrier    = VkImageMemoryBarrier.calloc(1, stack);
				barrier.get(0).sType$Default().srcAccessMask(VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
				       .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT).oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
				       .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL).image(image.handle)
				       .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				       .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
				VK10.vkCmdPipelineBarrier(rawCommand, VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
				                          VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, barrier);
				var copy = VkBufferImageCopy.calloc(1, stack);
				copy.get(0).imageSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1))
				    .imageExtent(e -> e.width(size.width).height(size.height).depth(1));
				VK10.vkCmdCopyImageToBuffer(rawCommand, image.handle, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback.buffer.handle, copy);
			}
		});
		try(var mapped = readback.update()){
			ByteBuffer pixels = mapped.getBuffer();
			byte[]     out    = new byte[size.width*size.height*4];
			pixels.get(out);
			return out;
		}
	}
	
	/** Null if all pixels are equal, else a description of the first mismatch. */
	static Diff diff(byte[] a, byte[] b){
		if(a.length != b.length) throw new IllegalArgumentException("length " + a.length + " != " + b.length);
		int pixels = 0, first = -1;
		for(int i = 0; i<a.length; i++)
			if(a[i] != b[i]){
				pixels++;
				if(first<0) first = i/4;
			}
		return pixels == 0? null : new Diff(pixels, first, pixel(a, first), pixel(b, first));
	}
	
	static String pixel(byte[] data, int index){
		int o = index*4;
		return "rgba(" + Byte.toUnsignedInt(data[o]) + ", " + Byte.toUnsignedInt(data[o + 1]) + ", " + Byte.toUnsignedInt(data[o + 2]) + ")";
	}
}
