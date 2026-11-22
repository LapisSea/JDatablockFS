package com.lapissea.dfs.inspect.display;

import com.lapissea.dfs.logging.Log;

import static org.lwjgl.glfw.GLFW.GLFW_PLATFORM;
import static org.lwjgl.glfw.GLFW.GLFW_PLATFORM_X11;
import static org.lwjgl.glfw.GLFW.glfwInitHint;
import static org.lwjgl.glfw.GLFW.glfwPlatformSupported;

public final class GlfwPlatform{
	private GlfwPlatform(){ }
	
	/**
	 * Should run before glfw init
	 */
	public static void select(boolean popOutWindows){
		if(!popOutWindows || !isWaylandSession()) return;
		if(!hasEnv("DISPLAY")){
			Log.info("Pop-out windows are unavailable: Wayland session without XWayland");
			return;
		}
		if(!glfwPlatformSupported(GLFW_PLATFORM_X11)){
			Log.info("Pop-out windows are unavailable: GLFW was built without X11 support");
			return;
		}
		glfwInitHint(GLFW_PLATFORM, GLFW_PLATFORM_X11);
		Log.info("Using XWayland for ImGui window management (\"Pop-out windows\" setting for wayland)");
	}
	
	private static boolean isWaylandSession(){
		if(!System.getProperty("os.name", "").toLowerCase().contains("linux")) return false;
		return "wayland".equalsIgnoreCase(System.getenv("XDG_SESSION_TYPE")) || hasEnv("WAYLAND_DISPLAY");
	}
	private static boolean hasEnv(String name){
		var value = System.getenv(name);
		return value != null && !value.isBlank();
	}
}
