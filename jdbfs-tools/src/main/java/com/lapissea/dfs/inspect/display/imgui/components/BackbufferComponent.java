package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.imgui.UIComponent;
import com.lapissea.dfs.inspect.display.vk.CommandBuffer;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import imgui.ImGui;
import imgui.flag.ImGuiStyleVar;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import org.joml.Vector4f;

public abstract class BackbufferComponent implements UIComponent{
	
	protected final Vector4f clearColor = new Vector4f(0, 0, 0, 1);
	
	private final BackbufferView view;
	private final ImBoolean      open;
	
	private int mouseX, mouseY;
	
	public BackbufferComponent(VulkanCore core, ImBoolean open, ImInt sampleEnumIndex) throws VulkanCodeException{
		this.open = open;
		view = new BackbufferView(core, sampleEnumIndex, clearColor);
	}
	
	protected void renderOverlay(int width, int height){ }
	protected abstract boolean needsRerender();
	protected abstract void renderBackbuffer(DeviceGC deviceGC, CommandBuffer cmdBuffer, Extent2D viewSize) throws VulkanCodeException;
	
	protected int mouseX()                             { return mouseX; }
	protected int mouseY()                             { return mouseY; }
	
	protected boolean mouseOver(){
		return ImGui.isWindowHovered() && mouseX>=0 && mouseY>=0;
	}
	
	@Override
	public void imRender(DeviceGC deviceGC, TextureRegistry.Scope tScope){
		if(!open.get()) return;
		
		ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 0, 0);
		try{
			Panels.window("byteGrid", open, () -> renderContent(deviceGC, tScope));
		}finally{
			ImGui.popStyleVar();
		}
	}
	
	private void renderContent(DeviceGC deviceGC, TextureRegistry.Scope tScope){
		var width  = (int)ImGui.getContentRegionAvailX();
		var height = (int)ImGui.getContentRegionAvailY();
		if(width<=0 || height<=0) return;
		
		var pos = ImGui.getMousePos();
		if(pos.x != 0 && pos.y != 0){
			pos.x -= ImGui.getWindowPosX() + ImGui.getCursorPosX();
			pos.y -= ImGui.getWindowPosY() + ImGui.getCursorPosY();
		}
		mouseX = (int)pos.x;
		mouseY = (int)pos.y;
		
		view.update(deviceGC, tScope, width, height, needsRerender(), this::renderBackbuffer);
		
		ImGui.image(view.imageID(), width, height, 0, 0, view.uvWidth(), view.uvHeight());
		renderOverlay(width, height);
	}
	
	@Override
	public void unload(TextureRegistry.Scope tScope) throws VulkanCodeException{
		view.destroy();
	}
}
