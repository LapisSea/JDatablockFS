package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.ShaderCompiler;
import com.lapissea.dfs.inspect.display.grid.GridElementsTest;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.vk.DrawUtilsVK;
import com.lapissea.dfs.inspect.display.vk.enums.VkShaderStageFlag;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.tools.DrawFont;
import org.joml.Matrix3x2f;
import org.lwjgl.vulkan.VK12;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class GridDetailTest{
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c)                               { return true; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};
	private static Geometry.IndexedMesh quad(){
		var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
		DrawUtilsVK.fillQuad(mesh, Col.BLUE, 0, 0, 20, 20);
		return mesh;
	}
	
	@Test
	public void overlappingBatchesPreserveOrderAndDetailLevels(){
		var grid = new GridUtils.ByteGridSize(16, 20, new Extent2D(320, 600));
		for(PrimitiveBuffer buffer : List.of(new MultiRendererBuffer.TokenBuilder(FONT), new MergingPrimitiveBuffer(FONT, grid, true))){
			buffer.renderMesh(quad());
			buffer.withMinimumBytePixels(6, () -> {
				buffer.renderMesh(quad());
				buffer.withMinimumBytePixels(8, () -> buffer.renderMesh(quad()));
				buffer.renderMesh(quad());
			});
			buffer.renderMesh(quad());
			var levels = new ArrayList<Float>();
			buffer.tokens().forEach(t -> levels.add(buffer.minimumBytePixels(t)));
			assertEquals(levels, List.of(0F, 6F, 8F, 6F, 0F));
			try{
				buffer.withMinimumBytePixels(20, () -> { throw new IllegalStateException(); });
			}catch(IllegalStateException expected){ }
			buffer.renderMesh(quad());
			levels.clear();
			buffer.tokens().forEach(t -> levels.add(buffer.minimumBytePixels(t)));
			assertEquals(levels.getLast(), 0F, "An interrupted detail scope restores the previous level");
		}
		assertFalse(MultiRendererBuffer.detailVisible(6, 0.5F, 10));
		assertTrue(MultiRendererBuffer.detailVisible(6, 0.5F, 12));
		assertFalse(MultiRendererBuffer.detailVisible(8, 20, 0.25F));
		assertTrue(MultiRendererBuffer.detailVisible(0, 20, 0.25F));
	}
	
	@Test
	public void stringsAreCulledByTheirOwnScreenHeight(){
		var grid = new GridUtils.ByteGridSize(16, 20, new Extent2D(320, 600));
		for(PrimitiveBuffer buffer : List.of(new MultiRendererBuffer.TokenBuilder(FONT, grid), new MergingPrimitiveBuffer(FONT, grid, true), new MergingPrimitiveBuffer(FONT, grid, false))){
			buffer.renderFont(new MsdfFontRender.StringDraw(16, Col.WHITE, "a", 0, 0));
			buffer.renderFont(new MsdfFontRender.StringDraw(16.0001F, Col.WHITE, "b", 0, 0));
			buffer.renderFont(new MsdfFontRender.StringDraw(8, Col.WHITE, "c", 0, 30));
			buffer.withMinimumBytePixels(20, () -> buffer.renderFont(new MsdfFontRender.StringDraw(16, Col.WHITE, "d", 0, 60)));
			buffer.finalizeBuffer();
			var levels = new ArrayList<Float>();
			buffer.tokens().forEach(t -> levels.add(buffer.minimumBytePixels(t)));
			float full = MsdfFontRender.MIN_TEXT_HEIGHT*20/16, half = MsdfFontRender.MIN_TEXT_HEIGHT*20/8;
			assertEquals(levels, List.of(full, half, 20F), "Float noise shares a batch, explicit scopes still apply");
			assertTrue(MultiRendererBuffer.detailVisible(full, grid.byteSize(), MsdfFontRender.MIN_TEXT_HEIGHT/16));
			assertFalse(MultiRendererBuffer.detailVisible(full, grid.byteSize(), MsdfFontRender.MIN_TEXT_HEIGHT/16*0.95F));
		}
		var unscaled = new MultiRendererBuffer.TokenBuilder(FONT);
		unscaled.renderFont(new MsdfFontRender.StringDraw(1, Col.WHITE, "a", 0, 0));
		assertEquals(unscaled.minimumBytePixels(unscaled.tokens().iterator().next()), 0F, "Screen-space buffers do not cull text");
	}
	
	@Test
	public void smallScenesRetainTheSameFieldLabelsAndBitDetails() throws Exception{
		var cluster = Cluster.emptyMem();
		cluster.roots().builder("details").withGenerator(GridElementsTest.Values::new).request();
		List<String> previous = null;
		for(float byteSize : new float[]{20, 0.5F}){
			var grid   = new GridUtils.ByteGridSize(16, byteSize, new Extent2D(320, 600));
			var buffer = new MultiRendererBuffer.TokenBuilder(FONT, grid);
			var scene  = new GridScene(buffer, new SessionSetView.FrameData(MemoryData.of(cluster.getSource().readAll()), IPC.RangeSet.EMPTY, ""), grid);
			scene.build();
			var     labels = new ArrayList<String>();
			boolean bits   = false;
			for(var token : buffer.tokens()){
				if(token instanceof PrimitiveBuffer.TokenSet.Strings strings && buffer.minimumBytePixels(token)>=6){
					strings.strings().stream().filter(s -> s.string().length()>1).forEach(s -> labels.add(s.string()));
				}
				if(token instanceof PrimitiveBuffer.TokenSet.Meshes && buffer.minimumBytePixels(token) == 8) bits = true;
			}
			assertTrue(bits, "Bit panels are cached even when initially too small to display");
			assertTrue(labels.stream().anyMatch(s -> s.contains("floats[0]")));
			assertTrue(labels.stream().anyMatch(s -> s.contains("Decoded")));
			if(previous != null) assertEquals(labels, previous, "Label fitting is independent of the scene's initial byte size");
			previous = labels;
		}
	}
	
	@Test
	public void fontScaleIncludesTheCameraAndBothShaderEncodingsCompile() throws Exception{
		var size       = new Extent2D(320, 600);
		var projection = new Matrix3x2f().scale(2F/size.width, 2F/size.height);
		assertEquals(MsdfFontRender.pixelScale(size, projection), 1F, 0.00001F);
		assertEquals(MsdfFontRender.pixelScale(size, new Matrix3x2f(projection).translate(10, 20).scale(12)), 12F, 0.00001F);
		for(boolean packed : new boolean[]{false, true}){
			assertTrue(ShaderCompiler.glslToSpirv("/shaders/msdfFont.vert", VkShaderStageFlag.VERTEX, VK12.VK_API_VERSION_1_2, packed).hasRemaining());
		}
		assertTrue(ShaderCompiler.glslToSpirv("/shaders/msdfFont.frag", VkShaderStageFlag.FRAGMENT, VK12.VK_API_VERSION_1_2, false).hasRemaining());
	}
}
