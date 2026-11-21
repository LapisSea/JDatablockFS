module JDatablockFS.tools {
	requires java.desktop;
	requires org.joml;
	requires JDatablockFS.core;
	requires JDatablockFS.lz4;
	requires jlapisutil;
	requires IterablePP;
	requires glfw.window;
	requires org.lwjgl.glfw;
	requires org.lwjgl.opengl;
	requires com.google.gson;
	requires com.esotericsoftware.kryo;
	requires roaringbitmap;
	
	requires imgui.lwjgl3;
	requires imgui.binding;
	
	exports com.lapissea.dfs.tools.utils;
	exports com.lapissea.dfs.inspect;
	exports com.lapissea.dfs.inspect.logging;
	
	opens com.lapissea.dfs.tools;
}
