package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.DisplaySettings;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.imgui.UIComponent;
import imgui.ImGui;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;

import java.util.List;

public final class ErrorsComponent implements UIComponent{
	private final List<String> errors;
	private final ImBoolean    open;
	private final TracePanel   tracePanel = new TracePanel();
	
	public ErrorsComponent(List<String> errors, ImBoolean open){
		this.errors = errors;
		this.open = open;
	}
	
	public void bindSettings(DisplaySettings settings){
		tracePanel.bindSettings(settings, "errors.trace");
	}
	
	@Override
	public void imRender(DeviceGC deviceGC, TextureRegistry.Scope scope){
		if(!open.get()) return;
		Panels.window("Errors", open, ImGuiWindowFlags.HorizontalScrollbar, 650, 350, () -> {
			if(errors.isEmpty()){
				ImGui.textUnformatted("Hover a red pointer or damaged field to inspect its error.");
			}
			if(!errors.isEmpty()){
				tracePanel.render(errors);
			}
		});
	}
	
	@Override
	public void unload(TextureRegistry.Scope scope){ }
}
