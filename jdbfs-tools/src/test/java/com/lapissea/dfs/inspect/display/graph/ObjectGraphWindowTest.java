package com.lapissea.dfs.inspect.display.graph;

import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.imgui.components.ObjectGraphComponent;
import com.lapissea.dfs.io.impl.MemoryData;
import imgui.ImGui;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class ObjectGraphWindowTest{
	@Test
	public void closedAndCollapsedWindowsPauseProcessingAndRelaxation(){
		var context = ImGui.createContext();
		ImGui.setCurrentContext(context);
		try{
			var io = ImGui.getIO();
			io.setIniFilename(null);
			io.setDisplaySize(1200, 800);
			io.setDeltaTime(1F/60);
			io.getFonts().addFontDefault();
			io.getFonts().getTexDataAsRGBA32(new ImInt(), new ImInt());
			io.getFonts().setTexID(1);
			var open      = new ImBoolean(false);
			var component = new ObjectGraphComponent(open);
			var graph     = component.graph();
			render(component, false);
			assertEquals(graph.processedFrames(), 0L);
			assertEquals(graph.relaxationSteps(), 0L);
			open.set(true);
			render(component, false);
			render(component, false);
			assertEquals(graph.processedFrames(), 1L);
			assertTrue(graph.relaxationSteps()>0);
			long steps   = graph.relaxationSteps();
			var  invalid = new SessionSetView.FrameData(MemoryData.viewOf(new byte[]{1, 2, 3}), IPC.RangeSet.EMPTY, "");
			component.setFrameData(invalid);
			for(int i = 0; i<3; i++) render(component, true);
			assertEquals(graph.processedFrames(), 1L);
			assertEquals(graph.relaxationSteps(), steps);
			assertNull(graph.error());
			open.set(false);
			render(component, false);
			assertEquals(graph.relaxationSteps(), steps);
			open.set(true);
			render(component, false);
			assertEquals(graph.processedFrames(), 2L);
			assertNotNull(graph.error());
			assertTrue(graph.relaxationSteps()>steps);
		}finally{ ImGui.destroyContext(context); }
	}
	private static void render(ObjectGraphComponent component, boolean collapsed){
		ImGui.newFrame();
		ImGui.setNextWindowPos(20, 20);
		ImGui.setNextWindowCollapsed(collapsed);
		component.imRender(null, null);
		ImGui.render();
	}
}
