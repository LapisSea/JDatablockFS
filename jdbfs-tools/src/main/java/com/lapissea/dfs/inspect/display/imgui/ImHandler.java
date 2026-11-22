package com.lapissea.dfs.inspect.display.imgui;

import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.VulkanWindow;
import com.lapissea.dfs.inspect.display.renderers.ImGUIRenderer;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiConfigFlags;

import java.util.ArrayList;
import java.util.List;

public class ImHandler{
	
	private final ImGuiImpl     imGuiImpl;
	private final ImGUIRenderer imGuiRenderer;
	
	private final List<UIComponent> components = new ArrayList<>();
	
	// Kept alive, the atlas is rebuilt from it whenever the text size changes
	private final byte[] fontData;
	private       float  bakedFontSize = ImTools.FONT_BASE_SIZE;
	private       float  drawnFontSize = ImTools.FONT_BASE_SIZE;
	
	public ImHandler(VulkanCore core, VulkanWindow window, ImGUIRenderer imGuiRenderer, boolean popOutWindows){
		this.imGuiRenderer = imGuiRenderer;
		
		ImGui.setCurrentContext(ImGui.createContext());
		
		ImGuiIO io = ImGui.getIO();
		io.addConfigFlags(ImGuiConfigFlags.DockingEnable|ImGuiConfigFlags.NavEnableKeyboard|ImGuiConfigFlags.DpiEnableScaleFonts);
		if(popOutWindows && ImGuiImpl.supportsViewports()){
			// Not DpiEnableScaleViewports: rescaling windows on a DPI change loops when a window straddles monitors of
			// different scale, or a tooltip viewport is recreated. Fonts still follow the DPI
			io.addConfigFlags(ImGuiConfigFlags.ViewportsEnable);
		}
		io.setConfigDockingTransparentPayload(true);
		io.setConfigWindowsResizeFromEdges(true);
		
		
		fontData = ImTools.loadFont("/font/CourierPrime/Regular/font.ttf");
		ImTools.bakeFont(io, fontData, bakedFontSize);
		
		imGuiImpl = new ImGuiImpl(core, imGuiRenderer);
		imGuiImpl.init(window, true);
		
		imGuiRenderer.checkFonts(null);
	}
	
	public void addComponent(UIComponent component){
		components.add(component);
	}
	
	public void newFrame(DeviceGC deviceGC){
		if(bakedFontSize != drawnFontSize){
			bakedFontSize = drawnFontSize;
			ImTools.bakeFont(ImGui.getIO(), fontData, bakedFontSize);
		}
		imGuiRenderer.checkFonts(deviceGC);
		imGuiImpl.newFrame();
		ImGui.newFrame();
		drawnFontSize = mainViewportFontSize();
		try{
			renderImGUI(deviceGC);
		}finally{
			ImGui.render();
			ImGui.updatePlatformWindows();
		}
	}
	
	
	private static float mainViewportFontSize(){
		var style = ImGui.getStyle();
		var size  = ImTools.FONT_BASE_SIZE*style.getFontScaleMain()*style.getFontScaleDpi();
		if(!(size>0)) return ImTools.FONT_BASE_SIZE;
		return Math.clamp(Math.round(size*2)/2F, 6, 96);
	}
	
	private void renderImGUI(DeviceGC deviceGC){
		Panels.newFrame();
		
		for(UIComponent component : components){
			component.imRender(deviceGC, imGuiRenderer.textureScope);
		}
//		ImGui.showDemoWindow();
//		ImGui.showMetricsWindow();
	}
	
	
	public void close(DeviceGC deviceGC) throws VulkanCodeException{
		// The context is never destroyed, so layout changes from the last few seconds would only be in memory.
		var ini = ImGui.getIO().getIniFilename();
		if(ini != null) ImGui.saveIniSettingsToDisk(ini);
		for(UIComponent component : components){
			component.unload(imGuiRenderer.textureScope);
		}
		imGuiImpl.shutdown();
	}
	
}
