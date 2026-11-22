package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.grid.GridCamera;
import com.lapissea.dfs.inspect.display.grid.GridElementsTest;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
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
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.tools.DrawFont;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.util.Map;

import static org.testng.Assert.fail;

/**
 * Merging may only reorder primitives which do not overlap. Rendering the same scene built with
 * and without merging must therefore produce identical pixels at every zoom.
 * Opt-in real Vulkan render/readback test: -Dbytegrid.gpu=true.
 */
public class MergePixelIdentityTest{
	private static final int                       WIDTH  = 900, HEIGHT = 600;
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c)                               { return true; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};
	
	@Test
	public void mergedSceneMatchesUnmergedPixelPerfect() throws Exception{
		if(!Boolean.getBoolean("bytegrid.gpu")) throw new SkipException("Requires a Vulkan device and desktop session");
		var grid  = new GridUtils.ByteGridSize(16, 4, new Extent2D(WIDTH, HEIGHT));
		var frame = frame();
		var size  = new Extent2D(WIDTH, HEIGHT);
		try(var core = new VulkanCore("Merge pixel identity", VKPresentMode.IMMEDIATE);
		    var multi = new MultiRendererBuffer(core);
		    var gc = new DeviceGC.BatchGC();
		    var mergedRes = new MultiRendererBuffer.RenderResource();
		    var plainRes  = new MultiRendererBuffer.RenderResource();
		    var image = core.device.createImage(WIDTH, HEIGHT, VkFormat.R8G8B8A8_UNORM,
		                                        Flags.of(VkImageUsageFlag.COLOR_ATTACHMENT, VkImageUsageFlag.TRANSFER_SRC),
		                                        VkSampleCountFlag.N1, 1);
		    var memory = image.allocateAndBindRequiredMemory(core.physicalDevice, VkMemoryPropertyFlag.DEVICE_LOCAL);
		    var view = image.createImageView(VkImageViewType.TYPE_2D, image.format, VkImageAspectFlag.COLOR);
		    var readback = core.device.allocateHostBuffer((long)WIDTH*HEIGHT*4, VkBufferUsageFlag.TRANSFER_DST)){
			var mergedToken = multi.upload(mergedRes, build(grid, frame, true), gc);
			var plainToken  = multi.upload(plainRes, build(grid, frame, false), gc);
			var renderPass  = core.getRenderPass(image.format, VkSampleCountFlag.N1, VkImageLayout.TRANSFER_SRC_OPTIMAL, true);
			try(var framebuffer = renderPass.createFrameBuffer(Map.of(RenderPass.AttachmentSlot.RESULT_IMAGE, view), size)){
				for(var camera : new GridCamera.View[]{GridCamera.View.IDENTITY, new GridCamera.View(4, -300, -150)}){
					var merged = GpuRenderHarness.render(core, multi, grid, mergedToken, camera, renderPass, framebuffer, size, image, readback, gc);
					var plain  = GpuRenderHarness.render(core, multi, grid, plainToken, camera, renderPass, framebuffer, size, image, readback, gc);
					var diff   = GpuRenderHarness.diff(merged, plain);
					if(diff != null)
						fail(diff.pixels() + " pixels differ at camera " + camera + ", first at (" + diff.firstPixelIndex()%WIDTH + ", " + diff.firstPixelIndex()/WIDTH + ")" +
						     " merged=" + diff.firstPixelA() + " plain=" + diff.firstPixelB());
				}
			}
		}
	}
	
	private static SessionSetView.FrameData frame() throws Exception{
		var cluster = Cluster.emptyMem();
		for(int i = 0; i<5; i++)cluster.roots().builder("values" + i).withGenerator(GridElementsTest.Values::new).request();
		// GridScene opens its own providers over the frame contents, so hand it an unclaimed view
		// instead of the cluster's source (which is owned by the cluster and would be rejected).
		return new SessionSetView.FrameData(MemoryData.viewOf(cluster.getSource().readAll()), IPC.RangeSet.EMPTY, "");
	}
	
	private static MergingPrimitiveBuffer build(GridUtils.ByteGridSize grid, SessionSetView.FrameData frame, boolean merge) throws Exception{
		var buffer = new MergingPrimitiveBuffer(FONT, grid, merge);
		var scene  = new GridScene(buffer, frame, grid);
		scene.build();
		return buffer;
	}
}
