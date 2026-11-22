package com.lapissea.dfs.inspect.display.primitives;

import com.lapissea.dfs.inspect.display.vk.enums.VkIndexType;
import org.testng.annotations.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;

/**
 * Covers the index type promotion paths (UINT8 -&gt; UINT16 -&gt; UINT32). The conversion loop
 * in growType double-multiplied byte offsets once the old element size was not 1, which crashed
 * when merged meshes grew past 65535 vertices.
 */
public class IndexBuilderTest{
	
	@Test
	public void growsThroughAllTypesKeepingContent(){
		var ib       = new IndexBuilder(8);
		var expected = new ArrayList<Integer>();
		
		for(int i = 0; i<200; i++){
			ib.addOffset(i, 0);
			expected.add(i);
		}
		assertEquals(ib.getType(), VkIndexType.UINT8);
		
		ib.addOffset(300, 0);
		expected.add(300);
		assertEquals(ib.getType(), VkIndexType.UINT16);
		
		//cross the 65535 boundary through the single index path
		ib.addOffset(70_000, 0);
		expected.add(70_000);
		assertEquals(ib.getType(), VkIndexType.UINT32);
		
		for(int i = 0; i<50; i++){
			ib.addOffset(i, 100_000);
			expected.add(100_000 + i);
		}
		verify(ib, expected);
	}
	
	@Test
	public void iterableAddSurvivesTypeGrowthAcrossChunks(){
		var ib = new IndexBuilder(4); //forces growth into several chunks
		
		var expected = new ArrayList<Integer>();
		for(int chunk = 0; chunk<100; chunk++){
			var part = new IndexBuilder();
			for(int i = 0; i<20; i++){
				part.addOffset(chunk*20 + i, 0);
				expected.add(chunk*20 + i);
			}
			//Geometry.IndexedMesh.add goes through this path, this is where the merged
			//meshes of a big scene cross 65535 vertices and promote
			ib.addOffset(part, 0);
		}
		assertEquals(ib.getType(), VkIndexType.UINT16);
		ib.addOffset(70_000, 0); //growType with several buffers queued
		expected.add(70_000);
		assertEquals(ib.getType(), VkIndexType.UINT32);
		verify(ib, expected);
	}
	
	@Test
	public void arrayAddSurvivesTypeGrowth(){
		var ib       = new IndexBuilder(4);
		var expected = new ArrayList<Integer>();
		for(int chunk = 0; chunk<300; chunk++){
			var arr = new int[]{chunk*10, chunk*10 + 1, chunk*10 + 2};
			ib.addOffset(arr, 0);
			for(int v : arr)expected.add(v);
		}
		verify(ib, expected);
	}
	
	@Test
	public void transferToConvertsTypeAndAppliesOffset(){
		var ib = new IndexBuilder(8);
		for(int i = 0; i<300; i++)ib.addOffset(i, 0);
		assertEquals(ib.getType(), VkIndexType.UINT16);
		
		var dest = ByteBuffer.allocate(ib.elementSize()*VkIndexType.UINT32.byteSize).order(ByteOrder.nativeOrder());
		ib.transferTo(dest, VkIndexType.UINT32, 7);
		
		var actual = new ArrayList<Integer>();
		for(int i = 0; i<ib.elementSize(); i++)actual.add(dest.getInt(i*4));
		for(int i = 0; i<300; i++)assertEquals(actual.get(i), i + 7, "element " + i);
	}
	
	private static void verify(IndexBuilder ib, List<Integer> expected){
		var actual = new ArrayList<Integer>();
		var iter   = ib.iterator();
		while(iter.hasNext())actual.add(iter.nextInt());
		assertEquals(actual, expected);
		assertEquals(ib.elementSize(), expected.size());
	}
}
