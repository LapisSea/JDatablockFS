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
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.iterableplus.Iters;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

/**
 * Synthetic merge experiments: element lists are submitted to MergingPrimitiveBuffer in order, and
 * the resulting set layout is compared against hand verified expectations.
 * Unrelated regions (nothing overlapping between them) must collapse into one set per type, and a
 * full screen quad submitted between the regions must split the merges into before and after.
 * The gpu variant (opt-in -Dbytegrid.gpu=true) additionally proves each layout renders pixel
 * identical to the unmerged dispatch order.
 */
public class MergeSyntheticTest{
	private static final int                        WIDTH  = 900, HEIGHT = 600;
	private static final GridUtils.ByteGridSize     GRID   = new GridUtils.ByteGridSize(16, 4, new Extent2D(WIDTH, HEIGHT));
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c)                               { return true; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};
	
	/**
	 * Three regions far apart, each drawing a quad with a letter on top of it. Within a region the
	 * primitives overlap, between regions nothing touches, so every quad may join one mesh set and
	 * every letter one string set.
	 */
	@Test
	public void unrelatedRegionsMergeIntoOneSetPerType(){
		assertLayout(region(0), "Meshes(1)", "Strings(1)");
		assertLayout(regions(2), "Meshes(2)", "Strings(2)");
		assertLayout(regions(3), "Meshes(3)", "Strings(3)");
		assertLayout(regions(5), "Meshes(5)", "Strings(5)");
	}
	
	/**
	 * A full screen quad submitted between the regions overlaps everything, so it must stay drawn
	 * above the earlier regions and below the later ones: the merges split into the regions before
	 * the quad, the quad itself (which absorbs the later quads, because appending them keeps them
	 * above it), and a fresh string set for the letters which must stay above the quads.
	 */
	@Test
	public void interruptingFullscreenQuadSplitsTheMerges(){
		List<Element> els = new ArrayList<>();
		els.addAll(region(0));
		els.add(new Quad(0, 0, WIDTH, HEIGHT, new Col(0.1F, 0.1F, 0.1F, 0.4F)));
		els.addAll(region(1));
		assertLayout(els, "Meshes(1)", "Strings(1)", "Meshes(2)", "Strings(1)");
		
		els = new ArrayList<>();
		els.addAll(regions(2));
		els.add(new Quad(0, 0, WIDTH, HEIGHT, new Col(0.1F, 0.1F, 0.1F, 0.4F)));
		els.addAll(region(2));
		els.addAll(region(3));
		assertLayout(els, "Meshes(2)", "Strings(2)", "Meshes(3)", "Strings(2)");
	}
	
	/**
	 * Control: regions which all overlap each other can not merge at all, every submission starts a
	 * fresh set because each previous letter sits between and overlaps the next quad.
	 */
	@Test
	public void overlappingRegionsNeverMerge(){
		List<Element> els = new ArrayList<>();
		for(int i = 0; i<3; i++){
			els.add(new Quad(40 + i*15, 80 + i*10, 200, 140, color(i*2)));
			els.add(new Glyph(60 + i*15, 200 + i*10, 60, color(i*2 + 1)));
		}
		assertLayout(els, "Meshes(1)", "Strings(1)", "Meshes(1)", "Strings(1)", "Meshes(1)", "Strings(1)");
	}
	
	@Test
	public void mergedLayoutsRenderIdenticalToDispatchOrder() throws Exception{
		if(!Boolean.getBoolean("bytegrid.gpu")) throw new SkipException("Requires a Vulkan device and desktop session");
		Map<String, List<Element>> layouts = Map.of(
			"unrelated", regions(3),
			"interruptingQuad", List.of(
				region(0).getFirst(), region(0).getLast(),
				new Quad(0, 0, WIDTH, HEIGHT, new Col(0.1F, 0.1F, 0.1F, 0.4F)),
				region(1).getFirst(), region(1).getLast()
			),
			"overlapping", List.of(
				new Quad(40, 80, 200, 140, color(0)), new Glyph(60, 200, 60, color(1)),
				new Quad(55, 90, 200, 140, color(2)), new Glyph(75, 210, 60, color(3))
			)
		);
		try(var core = new VulkanCore("Merge synthetic", VKPresentMode.IMMEDIATE);
		    var multi = new MultiRendererBuffer(core);
		    var gc = new DeviceGC.BatchGC();
		    var image = core.device.createImage(WIDTH, HEIGHT, VkFormat.R8G8B8A8_UNORM,
		                                        Flags.of(VkImageUsageFlag.COLOR_ATTACHMENT, VkImageUsageFlag.TRANSFER_SRC),
		                                        VkSampleCountFlag.N1, 1);
		    var memory = image.allocateAndBindRequiredMemory(core.physicalDevice, VkMemoryPropertyFlag.DEVICE_LOCAL);
		    var view = image.createImageView(VkImageViewType.TYPE_2D, image.format, VkImageAspectFlag.COLOR);
		    var readback = core.device.allocateHostBuffer((long)WIDTH*HEIGHT*4, VkBufferUsageFlag.TRANSFER_DST)){
			var size       = new Extent2D(WIDTH, HEIGHT);
			var renderPass = core.getRenderPass(image.format, VkSampleCountFlag.N1, VkImageLayout.TRANSFER_SRC_OPTIMAL, true);
			try(var framebuffer = renderPass.createFrameBuffer(Map.of(RenderPass.AttachmentSlot.RESULT_IMAGE, view), size)){
				for(var layout : layouts.entrySet()){
					var mergedToken = multi.upload(new MultiRendererBuffer.RenderResource(), build(layout.getValue(), true), gc);
					var plainToken  = multi.upload(new MultiRendererBuffer.RenderResource(), build(layout.getValue(), false), gc);
					for(var camera : new GridCamera.View[]{GridCamera.View.IDENTITY, new GridCamera.View(4, -300, -150)}){
						var merged = GpuRenderHarness.render(core, multi, GRID, mergedToken, camera, renderPass, framebuffer, size, image, readback, gc);
						var plain  = GpuRenderHarness.render(core, multi, GRID, plainToken, camera, renderPass, framebuffer, size, image, readback, gc);
						var diff   = GpuRenderHarness.diff(merged, plain);
						assertNull(diff, layout.getKey() + " at camera " + camera + ": " + (diff == null? "" :
							"pixels differ, first at (" + diff.firstPixelIndex()%WIDTH + ", " + diff.firstPixelIndex()/WIDTH + ")" +
							" merged=" + diff.firstPixelA() + " plain=" + diff.firstPixelB()));
					}
				}
			}
		}
	}
	
	/*
	 * ============================ elements ============================
	 */
	
	sealed interface Element permits Quad, Glyph{ }
	
	record Quad(float x, float y, float width, float height, Col color) implements Element{ }
	/** The letter A, bounding box (x, y-h) to (x + h/2, y) with the test font stub. */
	record Glyph(float x, float y, float height, Col color) implements Element{ }
	
	private static Col color(int i){
		return new Col(0.2F + 0.13F*(i%6), 0.3F + 0.11F*((i+2)%7), 0.5F + 0.09F*((i+4)%5), 1);
	}
	
	/** One region: a quad with a letter drawn on top of it. Regions are far apart from each other. */
	private static List<Element> region(int index){
		float x = 40 + index*260, y = 80;
		return List.of(
			new Quad(x, y, 200, 140, color(index*2)),
			new Glyph(x + 30, y + 120, 60, color(index*2 + 1))
		);
	}
	
	private static List<Element> regions(int count){
		List<Element> els = new ArrayList<>();
		for(int i = 0; i<count; i++)els.addAll(region(i));
		return els;
	}
	
	private static void dispatch(PrimitiveBuffer buffer, List<Element> elements){
		for(Element e : elements)
			switch(e){
				case Quad(float x, float y, float w, float h, Col col) -> {
					var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
					DrawUtilsVK.fillQuad(mesh, col, x, y, w, h);
					buffer.renderMeshes(List.of(mesh));
				}
				case Glyph(float x, float y, float h, Col col) ->
					buffer.renderFont(new MsdfFontRender.StringDraw(h, col, "A", x, y));
			}
	}
	
	private static MergingPrimitiveBuffer build(List<Element> elements, boolean merge){
		var buffer = new MergingPrimitiveBuffer(FONT, GRID, merge);
		dispatch(buffer, elements);
		return buffer;
	}
	
	/**
	 * The set layout as readable strings, one per set: class and member count. Merged mesh sets
	 * concatenate their quads into single meshes, so mesh members are counted by vertices.
	 */
	private static List<String> layout(MergingPrimitiveBuffer buffer){
		buffer.tokenCount(); // triggers the deferred merge solve
		List<String> res = new ArrayList<>();
		for(var set : buffer.tokens)
			switch(set.tokens()){
				case PrimitiveBuffer.TokenSet.Meshes(var meshes) ->
					res.add("Meshes(" + Iters.from(meshes).mapToInt(m -> m.verts().size()).sum()/4 + ")");
				case PrimitiveBuffer.TokenSet.Strings(var strings) ->
					res.add("Strings(" + strings.size() + ")");
				default -> throw new IllegalStateException("unexpected set " + set.tokens().getClass());
			}
		return res;
	}
	
	private static void assertLayout(List<Element> elements, String... expectedSets){
		assertEquals(layout(build(elements, true)), List.of(expectedSets),
		             "wrong merge layout for " + elements.size() + " elements: " + elements);
	}
}
