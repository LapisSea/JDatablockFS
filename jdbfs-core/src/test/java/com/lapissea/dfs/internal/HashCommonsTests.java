package com.lapissea.dfs.internal;

import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

public class HashCommonsTests{
	
	private static final int MIN_HASH_KEY = 0x7EC69360;
	
	@Test
	public void keyHashesToMinimumInteger(){
		assertEquals(HashCommons.mixMurmur32(Integer.hashCode(MIN_HASH_KEY)), Integer.MIN_VALUE);
		assertEquals(HashCommons.toHash(MIN_HASH_KEY), 0, "Math.abs(MIN_VALUE) is negative, so it must map to 0");
	}
}
