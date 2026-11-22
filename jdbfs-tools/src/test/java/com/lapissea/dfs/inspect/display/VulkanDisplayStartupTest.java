package com.lapissea.dfs.inspect.display;

import com.lapissea.glfw.GlfwWindow;
import org.lwjgl.glfw.GLFW;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.assertTrue;

/**
 * Opt-in desktop regression: -Ddisplay.gpu=true.
 */
public class VulkanDisplayStartupTest{
	@Test
	public void showingAnOffscreenWindowDoesNotRenderFromPositionCallbacks() throws Exception{
		if(!Boolean.getBoolean("display.gpu")) throw new SkipException("Requires a Vulkan device and Wayland desktop session");
		GlfwWindow.initGLFW();
		if(GLFW.glfwGetPlatform() != GLFW.GLFW_PLATFORM_WAYLAND) throw new SkipException("Wayland startup regression");
		var stateFile     = Path.of("winRemember.json");
		var previousState = Files.exists(stateFile)? Files.readAllBytes(stateFile) : null;
		try{
			for(int i = 0; i<6; i++){
				try(var display = new VulkanDisplay()){
					var field = VulkanDisplay.class.getDeclaredField("window");
					field.setAccessible(true);
					var window = ((VulkanWindow)field.get(display)).getGlfwWindow();
					var callbacks = new AtomicInteger();
					Runnable onEvent = () -> {
						callbacks.incrementAndGet();
						// End the loop after its startup frame. show() still needs to finish first.
						window.requestClose();
					};
					var cb = window.callbacks();
					cb.windowPos.add((w, x, y) -> onEvent.run());
					cb.windowSize.add((w, x, y) -> onEvent.run());
					cb.framebufferSize.add((w, x, y) -> onEvent.run());
					// show() configures the window before its Wayland role exists. Rendering from a callback
					// dispatched during it used to commit a buffer too early.
					display.run();
					assertTrue(callbacks.get()>0, "Must exercise window callbacks during startup");
				}
			}
		}finally{
			if(previousState == null) Files.deleteIfExists(stateFile);
			else Files.write(stateFile, previousState);
		}
	}
}
