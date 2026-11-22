package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.grid.GridCamera;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.enums.VKPresentMode;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import org.testng.SkipException;
import org.testng.annotations.Test;

import static org.testng.Assert.fail;

/**
 * Merging may only reorder primitives which do not overlap. Rendering the same scene built with
 * and without merging must therefore produce identical pixels at every zoom.
 * Opt-in real Vulkan render/readback test: -Dbytegrid.gpu=true.
 */
public class MergePixelIdentityTest{
	private static final int                       WIDTH  = 900, HEIGHT = 600;
	private static final PrimitiveBuffer.FontRednerer FONT = TestFonts.HALF_WIDTH;
	
	@Test
	public void mergedSceneMatchesUnmergedPixelPerfect() throws Exception{
		if(!Boolean.getBoolean("bytegrid.gpu")) throw new SkipException("Requires a Vulkan device and desktop session");
		var grid  = new GridUtils.ByteGridSize(16, 4, new Extent2D(WIDTH, HEIGHT));
		var frame = GpuRenderHarness.valuesFrame();
		try(var core = new VulkanCore("Merge pixel identity", VKPresentMode.IMMEDIATE);
		    var multi = new MultiRendererBuffer(core);
		    var gc = new DeviceGC.BatchGC();
		    var mergedRes = new MultiRendererBuffer.RenderResource();
		    var plainRes  = new MultiRendererBuffer.RenderResource();
		    var target = new GpuRenderHarness.Target(core, WIDTH, HEIGHT)){
			var mergedToken = multi.upload(mergedRes, GpuRenderHarness.buildScene(FONT, grid, frame, true), gc);
			var plainToken  = multi.upload(plainRes, GpuRenderHarness.buildScene(FONT, grid, frame, false), gc);
			for(var camera : new GridCamera.View[]{GridCamera.View.IDENTITY, new GridCamera.View(4, -300, -150)}){
				var merged = target.render(core, multi, grid, mergedToken, camera, gc);
				var plain  = target.render(core, multi, grid, plainToken, camera, gc);
				var diff   = GpuRenderHarness.diff(merged, plain);
				if(diff != null)
					fail(diff.pixels() + " pixels differ at camera " + camera + ", first at (" + diff.firstPixelIndex()%WIDTH + ", " + diff.firstPixelIndex()/WIDTH + ")" +
					     " merged=" + diff.firstPixelA() + " plain=" + diff.firstPixelB());
			}
		}
	}
}
