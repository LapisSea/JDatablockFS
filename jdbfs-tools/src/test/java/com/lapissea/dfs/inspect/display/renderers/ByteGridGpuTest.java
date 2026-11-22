package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.grid.GridCamera;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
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
import com.lapissea.dfs.inspect.display.vk.wrap.RenderPass;
import com.lapissea.dfs.tools.DrawUtils.Range;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Opt-in real Vulkan render/readback test: -Dbytegrid.gpu=true.
 */
public class ByteGridGpuTest{
	@Test
	public void renderMultipleBuffersAndReadBackGlobalPositions() throws Exception{
		if(!Boolean.getBoolean("bytegrid.gpu")) throw new SkipException("Requires a Vulkan device and desktop session");
		try(var core = new VulkanCore("Byte grid regression", VKPresentMode.IMMEDIATE)){
			checkRender(core, 4*1024*1024 + 17, 2049, 1);
			checkRender(core, 2*ByteGridChunks.WINDOW_SIZE + 17, 317, 6);
			checkRender(core, 2*ByteGridChunks.WINDOW_SIZE + 17, 317, 4);
			checkRender(core, 2*ByteGridChunks.WINDOW_SIZE + 17, 317, 6, new GridCamera.View(2, -2000, -1200));
		}
	}
	
	private static void checkRender(VulkanCore core, int count, int width, int scale) throws Exception{
		checkRender(core, count, width, scale, null);
	}
	
	private static void checkRender(VulkanCore core, int count, int width, int scale, GridCamera.View camera) throws Exception{
		var bytes = new byte[count];
		Arrays.fill(bytes, (byte)255);
		if(scale == 4){
			// Same density, very different unsigned values: both must draw half-height bars.
			for(int i = 0; i<count; i++) bytes[i] = (byte)(i%2 == 0? 0x0F : 0xF0);
		}
		var chunks = ByteGridChunks.split(List.of(new PrimitiveBuffer.ByteToken(0, bytes,
		                                                                        List.of(new ByteGridRender.DrawRange(0, count, Col.WHITE)),
		                                                                        List.of(new ByteGridRender.IOEvent(65534, 65538, ByteGridRender.IOEvent.Type.WRITE))
		)));
		var size      = new Extent2D(width*scale, ((count + width - 1)/width)*scale);
		var resources = new ArrayList<ByteGridRender.RenderResource>();
		try(var renderer = new ByteGridRender(core);
		    var multi = camera == null? null : new MultiRendererBuffer(core);
		    var multiRes = camera == null? null : new MultiRendererBuffer.RenderResource();
		    var gc = new DeviceGC.BatchGC();
		    var image = core.device.createImage(size.width, size.height, VkFormat.R8G8B8A8_UNORM,
		                                        Flags.of(VkImageUsageFlag.COLOR_ATTACHMENT, VkImageUsageFlag.TRANSFER_SRC), VkSampleCountFlag.N1, 1);
		    var memory = image.allocateAndBindRequiredMemory(core.physicalDevice, VkMemoryPropertyFlag.DEVICE_LOCAL);
		    var view = image.createImageView(VkImageViewType.TYPE_2D, image.format, VkImageAspectFlag.COLOR);
		    var readback = core.device.allocateHostBuffer((long)size.width*size.height*4, VkBufferUsageFlag.TRANSFER_DST)){
			var renderPass = core.getRenderPass(image.format, VkSampleCountFlag.N1, VkImageLayout.TRANSFER_SRC_OPTIMAL, true);
			try(var framebuffer = renderPass.createFrameBuffer(Map.of(RenderPass.AttachmentSlot.RESULT_IMAGE, view), size)){
				try{
					var                             tokens     = new ArrayList<ByteGridRender.RenderToken>();
					var                             grid       = new GridUtils.ByteGridSize(width, scale, size);
					MultiRendererBuffer.RenderToken multiToken = null;
					if(multi != null){
						var data = new MergingPrimitiveBuffer(multi.getFontRender(), grid, true);
						data.renderBytes(0, bytes, List.of(new ByteGridRender.DrawRange(0, count, Col.WHITE)),
						                 List.of(new ByteGridRender.IOEvent(65534, 65538, ByteGridRender.IOEvent.Type.WRITE)));
						var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
						DrawUtilsVK.fillByteRange(grid, mesh, Col.RED, Range.fromSize(65538, 1));
						data.withMinimumBytePixels(12, () -> {
							data.renderMesh(mesh);
							var label = new MsdfFontRender.StringDraw(4, Col.GREEN, "X", (65540%width)*scale, (65540/width)*scale + 4);
							data.renderFont(label, new MsdfFontRender.StringDraw(4, Col.BLUE, "X", label.x() + 10, label.y(), 1, 4));
							data.renderFont(new MsdfFontRender.StringDraw(1, Col.RED, "X", label.x() + 20, label.y() + 10));
						});
						multiToken = multi.upload(multiRes, data, gc);
						
						assertEquals(multiToken.deferredStringsPending(), 2, "text is deferred, not uploaded eagerly");
						assertEquals(multiToken.deferredStringsRecorded(), 0, "nothing is recorded at upload time");
					}
					for(var chunk : multi == null? chunks : List.<ByteGridChunks.Chunk>of()){
						var resource = new ByteGridRender.RenderResource();
						resources.add(resource);
						tokens.add(renderer.record(gc, resource, chunk.tokens(), chunk.byteOffset()));
					}
					var uploaded = multiToken;
					// Zoom out and back in using the same uploaded resources and draw tokens.
					for(var activeCamera : camera == null? List.of(GridCamera.View.IDENTITY) :
					                       List.of(camera, new GridCamera.View(camera.scale()/2, camera.x()/2, camera.y()/2),
					                               new GridCamera.View(8, camera.x() - (65540%width)*scale*(8 - camera.scale()),
					                                                   camera.y() - ((65540/width)*scale + 4)*(8 - camera.scale())), camera)){
						boolean details  = activeCamera.scale()*scale>=12;
						var     counters = new MultiRendererBuffer.DrawStats();
						core.transientGraphicsBuffs.syncAction(cmd -> {
							try(var ignored = cmd.beginRenderPass(renderPass, framebuffer, size.asRect(), new Vector4f(0, 0, 0, 1))){
								if(multi == null) renderer.submit(size, cmd, new Matrix4f().scale(scale), width, tokens);
								else multi.submit(grid, size, uploaded, cmd, activeCamera, counters, gc);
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
						if(multi != null){
							assertTrue(counters.totalBatches>counters.drawnBatches, "Offscreen batches are counted as culled");
							assertTrue(counters.totalCalls>counters.drawnCalls);
							if(details) assertTrue(counters.totalBytes>counters.drawnBytes, "Offscreen byte chunk elements are excluded");
							assertTrue(counters.drawnBytes>0);
							assertEquals(counters.drawnTriangles, details? 2L : 0L, "Detail meshes respond to zoom without another upload");
							
							assertEquals(counters.drawnText, details? (activeCamera.scale() == 8? 3L : 2L) : 0L, "Cached small text retains its fill and outline when zoomed in");
						}
						try(var mapped = readback.update()){
							var pixels = mapped.getBuffer();
							if(multi != null){
								int     labelX = (int)((65540%width)*scale*activeCamera.scale() + activeCamera.x());
								int     labelY = (int)(((65540/width)*scale + 4)*activeCamera.scale() + activeCamera.y());
								boolean green  = false, blue = false, red = false;
								for(int y = labelY - 40; y<labelY + 100; y++)
									for(int x = labelX - 5; x<labelX + 200; x++){
										int offset = (y*size.width + x)*4;
										int r      = Byte.toUnsignedInt(pixels.get(offset)), g = Byte.toUnsignedInt(pixels.get(offset + 1)), b = Byte.toUnsignedInt(pixels.get(offset + 2));
										green |= g>r + 30 && g>b + 30;
										blue |= b>r + 30 && b>g + 30;
										red |= r>g + 30 && r>b + 30;
									}
								assertEquals(green, details, "Cached label appears only at the requested screen size");
								assertEquals(blue, activeCamera.scale() == 8, "Outlines wait for a readable font size");
								assertEquals(red, activeCamera.scale() == 8, "Tiny labels stay hidden until the actual font size passes the cutoff");
							}
							int checked = 0;
							for(int index : new int[]{0, 65533, 65534, 65535, 65536, 65537, 65538, 131071, 131072, count - 1}){
								int effectiveScale = (int)(scale*activeCamera.scale());
								int x              = (index%width)*effectiveScale + (int)activeCamera.x();
								int y              = (index/width)*effectiveScale + (int)activeCamera.y();
								if(x<0 || y<0 || x + effectiveScale>size.width || y + effectiveScale>size.height) continue;
								checked++;
								boolean overlay = camera != null && details && index == 65538;
								int     offset  = (y*size.width + x)*4;
								boolean write   = index>=65534 && index<65538;
								assertEquals(Byte.toUnsignedInt(pixels.get(offset)), 255, "red at byte " + index);
								assertEquals(Byte.toUnsignedInt(pixels.get(offset + 1)), overlay? 0 : 255, "green at byte " + index);
								assertEquals(Byte.toUnsignedInt(pixels.get(offset + 2)), overlay || scale<5 && write? 0 : 255, "blue at byte " + index);
								if(scale == 4){
									int mid = ((y + 1)*size.width + x)*4;
									assertEquals(Byte.toUnsignedInt(pixels.get(mid)), 255, "Set-bit density at byte " + index);
									assertEquals(Byte.toUnsignedInt(pixels.get(mid + 2)), write? 0 : 255);
								}
								if(scale>1){
									offset = ((y + effectiveScale - 1)*size.width + x + effectiveScale - 1)*4;
									assertEquals(Byte.toUnsignedInt(pixels.get(offset)), write || overlay? 255 : 0, "IO red at byte " + index);
									assertEquals(Byte.toUnsignedInt(pixels.get(offset + 1)), write? 255 : 0, "IO green at byte " + index);
									assertEquals(Byte.toUnsignedInt(pixels.get(offset + 2)), 0, "IO blue at byte " + index);
								}
							}
							assertTrue(checked>=4, "Read back visible bytes across the buffer boundary");
						}
					}
					if(multi != null){
						assertEquals(multiToken.deferredStringsRecorded(), 2, "text uploads only once it is zoomed into view");
					}
					// Reset/re-record all resources, including a zero-only window (no GPU buffer needed).
					for(var resource : resources) resource.reset();
					if(!resources.isEmpty())
						assertNull(renderer.record(gc, resources.getFirst(), List.of(new PrimitiveBuffer.ByteToken(0, new byte[65536],
						                                                                                           List.of(new ByteGridRender.DrawRange(0, 65536, Col.WHITE)), List.of())), 0));
				}finally{
					for(var resource : resources) resource.destroy();
				}
			}
		}
	}
}
