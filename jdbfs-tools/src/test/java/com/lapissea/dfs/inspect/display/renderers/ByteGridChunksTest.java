package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.inspect.ByteGridStress;
import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.ShaderCompiler;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.vk.enums.VkShaderStageFlag;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.iterableplus.Match;
import org.lwjgl.vulkan.VK12;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Random;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

public class ByteGridChunksTest{
	private static final int WINDOW = ByteGridChunks.WINDOW_SIZE;
	
	private static PrimitiveBuffer.ByteToken bytes(long offset, byte[] data, int from, int to){
		return new PrimitiveBuffer.ByteToken(offset, data, List.of(new ByteGridRender.DrawRange(from, to, Col.WHITE)), List.of());
	}
	
	@Test
	public void exactWindowAndLastByte(){
		var data   = new byte[WINDOW];
		var chunks = ByteGridChunks.split(List.of(bytes(0, data, 0, WINDOW)));
		assertEquals(chunks.size(), 1);
		assertEquals(chunks.getFirst().byteOffset(), 0);
		assertEquals(chunks.getFirst().tokens().getFirst().ranges().iterator().next().to(), WINDOW);
		assertCoverage(chunks, 0, WINDOW);
		chunks = ByteGridChunks.split(List.of(bytes(WINDOW - 1, new byte[2], WINDOW - 1, WINDOW + 1)));
		assertEquals(chunks.size(), 2);
		assertCoverage(chunks, WINDOW - 1, WINDOW + 1);
	}
	
	@Test
	public void partialDataOriginAcrossManyWindows(){
		int from = WINDOW - 7, to = WINDOW*4 + 13;
		var data = new byte[to - from];
		new Random(42).nextBytes(data);
		var chunks = ByteGridChunks.split(List.of(bytes(from, data, from, to)));
		assertEquals(chunks.size(), 5);
		assertCoverage(chunks, from, to);
		for(var chunk : chunks){
			var token = chunk.tokens().getFirst();
			assertSame(token.data(), data);
			for(var range : token.ranges()){
				for(int i = range.from(); i<range.to(); i++){
					assertEquals(token.data()[Math.toIntExact(i - token.dataOffset())], data[chunk.byteOffset() + i - from]);
				}
			}
		}
	}
	
	@Test
	public void writeAndReadEventsWithNoBackingBytes(){
		var chunks = ByteGridChunks.split(List.of(new PrimitiveBuffer.ByteToken(0, null, List.of(), List.of(
			new ByteGridRender.IOEvent(WINDOW - 2, WINDOW*3 + 4, ByteGridRender.IOEvent.Type.WRITE),
			new ByteGridRender.IOEvent(WINDOW, WINDOW + 3, ByteGridRender.IOEvent.Type.READ)
		))));
		assertEquals(chunks.size(), 4);
		int writes = 0, reads = 0;
		for(var chunk : chunks){
			for(var token : chunk.tokens()){
				assertNull(token.data());
				for(var event : token.ioEvents()){
					assertTrue(event.from()>=0 && event.to()<=WINDOW);
					if(event.type() == ByteGridRender.IOEvent.Type.WRITE) writes += event.to() - event.from();
					else reads += event.to() - event.from();
				}
			}
		}
		assertEquals(writes, WINDOW*2 + 6);
		assertEquals(reads, 3);
	}
	
	@Test
	public void emptyRangesAndSparseHighAddresses(){
		for(int empty : new int[]{0, 7, WINDOW, WINDOW + 1}){
			assertTrue(ByteGridChunks.split(List.of(bytes(empty, new byte[0], empty, empty))).isEmpty());
		}
		int from   = Integer.MAX_VALUE - 3;
		var chunks = ByteGridChunks.split(List.of(bytes(from, new byte[3], from, Integer.MAX_VALUE)));
		assertEquals(chunks.size(), 1);
		assertCoverage(chunks, from, Integer.MAX_VALUE);
	}
	
	@Test
	public void preserveOverlayOrderWithinEachWindow(){
		var chunks = ByteGridChunks.split(List.of(
			bytes(0, new byte[WINDOW + 2], 0, WINDOW + 2),
			bytes(WINDOW - 1, new byte[3], WINDOW - 1, WINDOW + 2)
		));
		for(var chunk : chunks){
			assertEquals(chunk.tokens().size(), 2);
			assertEquals(chunk.tokens().get(0).dataOffset(), -chunk.byteOffset());
			assertEquals(chunk.tokens().get(1).dataOffset(), WINDOW - 1 - chunk.byteOffset());
		}
	}
	
	@Test
	public void randomizedSplitsPreserveAddresses(){
		var random = new Random(87);
		for(int attempt = 0; attempt<100; attempt++){
			int from = random.nextInt(WINDOW*8), to = from + random.nextInt(WINDOW*3);
			assertCoverage(ByteGridChunks.split(List.of(bytes(from, new byte[to - from], from, to))), from, to);
		}
	}
	
	@Test
	public void byteGridShaderCompilesWithBothEncodings() throws Exception{
		for(boolean packed : new boolean[]{false, true}){
			assertTrue(ShaderCompiler.glslToSpirv("/shaders/ByteGrid.vert", VkShaderStageFlag.VERTEX, VK12.VK_API_VERSION_1_2, packed).hasRemaining());
		}
	}
	
	@Test
	public void buildLargeDatabaseScene() throws Exception{
		var frame = ByteGridStress.createFrame(4);
		var font = new PrimitiveBuffer.FontRednerer(){
			@Override
			public boolean canDisplay(char c)                               { return false; }
			@Override
			public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
		};
		var buffer = new MultiRendererBuffer.TokenBuilder(font);
		var grid   = GridUtils.ByteGridSize.compute(new Extent2D(1280, 720), frame.contents().getIOSize(), Match.empty());
		new GridScene(buffer, frame, grid).build();
		long largestAddress = 0;
		for(var set : buffer.tokens()){
			if(set instanceof PrimitiveBuffer.TokenSet.ByteEvents events){
				for(var chunk : ByteGridChunks.split(events.tokens())){
					for(var token : chunk.tokens()){
						for(var range : token.ranges()) largestAddress = Math.max(largestAddress, (long)chunk.byteOffset() + range.to());
					}
				}
			}
		}
		assertEquals(largestAddress, frame.contents().getIOSize());
		assertTrue(largestAddress>4*1024*1024);
	}
	
	private static void assertCoverage(List<ByteGridChunks.Chunk> chunks, int from, int to){
		long next = from;
		for(var chunk : chunks){
			assertEquals(chunk.byteOffset()%WINDOW, 0);
			for(var token : chunk.tokens()){
				for(var range : token.ranges()){
					assertTrue(range.from()>=0 && range.to()<=WINDOW);
					assertEquals((long)chunk.byteOffset() + range.from(), next);
					next = (long)chunk.byteOffset() + range.to();
				}
			}
		}
		assertEquals(next, (long)to);
	}
}
