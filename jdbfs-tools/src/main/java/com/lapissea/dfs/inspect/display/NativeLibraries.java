package com.lapissea.dfs.inspect.display;

import java.util.List;

/// Preload native libraries, prevents some deadlocks...
public final class NativeLibraries{
	private NativeLibraries(){ }
	
	private static final List<String> CLASSES = List.of(
		"org.lwjgl.system.Library",
		"org.lwjgl.system.jemalloc.JEmalloc",
		"org.lwjgl.vulkan.VK",
		"org.lwjgl.stb.STBImage",
		"org.lwjgl.glfw.GLFW",
		"org.lwjgl.util.shaderc.Shaderc",
		"imgui.ImGui"
	);
	
	private static boolean loaded;
	
	public static synchronized void load(){
		if(loaded) return;
		var loader = NativeLibraries.class.getClassLoader();
		for(var name : CLASSES){
			try{
				Class.forName(name, true, loader);
			}catch(ClassNotFoundException e){
				throw new IllegalStateException("Missing native binding " + name, e);
			}
		}
		loaded = true;
	}
}
