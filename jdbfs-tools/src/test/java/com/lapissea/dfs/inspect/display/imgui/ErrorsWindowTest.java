package com.lapissea.dfs.inspect.display.imgui;

import com.lapissea.dfs.inspect.display.imgui.components.ErrorsComponent;
import imgui.ImGui;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class ErrorsWindowTest{
	@Test
	public void retainedTracesRenderInClosableWindow(){
		var context = ImGui.createContext();
		// Creating a context keeps the previous one current, which may be a closed display's
		ImGui.setCurrentContext(context);
		try{
			var io = ImGui.getIO();
			io.setIniFilename(null);
			io.setDisplaySize(1200, 800);
			io.setDeltaTime(1F/60);
			io.getFonts().addFontDefault();
			io.getFonts().getTexDataAsRGBA32(new ImInt(), new ImInt());
			io.getFonts().setTexID(1);
			var errors    = new ArrayList<>(List.of("Reference entry\njava.io.IOException: damaged key\n\tat example.Reader.read(Reader.java:42)"));
			var open      = new ImBoolean(true);
			var component = new ErrorsComponent(errors, open);
			for(int i = 0; i<2; i++){
				ImGui.newFrame();
				component.imRender(null, null);
				ImGui.render();
			}
			assertTrue(ImGui.getDrawData().getTotalVtxCount()>0);
			assertEquals(errors.size(), 1, "Moving away from the grid leaves the trace available");
			open.set(false);
			ImGui.newFrame();
			component.imRender(null, null);
			ImGui.render();
			assertEquals(ImGui.getDrawData().getTotalVtxCount(), 0);
		}finally{ ImGui.destroyContext(context); }
	}
}
