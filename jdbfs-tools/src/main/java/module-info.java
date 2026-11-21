module JDatablockFS.tools {
	requires java.desktop;
	requires org.joml;
	requires JDatablockFS.core;
	requires JDatablockFS.lz4;
	requires jlapisutil;
	requires IterablePP;
	requires GLFWWindow;
	requires org.lwjgl.glfw;
	requires org.lwjgl.opengl;
	requires com.google.gson;
	requires com.esotericsoftware.kryo;
	requires roaringbitmap;
	
	requires imgui.lwjgl3;
	requires imgui.binding;
	requires org.lwjgl.vulkan;
	requires org.lwjgl.shaderc;
	requires org.lwjgl.stb;
	requires com.sun.jna;
	
	exports com.lapissea.dfs.tools.utils;
	exports com.lapissea.dfs.inspect;
	exports com.lapissea.dfs.inspect.logging;
	
	opens com.lapissea.dfs.tools;
}
