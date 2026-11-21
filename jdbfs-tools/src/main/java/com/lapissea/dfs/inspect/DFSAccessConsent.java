package com.lapissea.dfs.inspect;

import com.lapissea.dfs.type.IOInstance;

import java.lang.invoke.MethodHandles;

public class DFSAccessConsent{
	static{ IOInstance.allowFullAccess(MethodHandles.lookup()); }
}
