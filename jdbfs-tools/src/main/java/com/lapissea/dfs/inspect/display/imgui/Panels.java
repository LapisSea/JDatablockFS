package com.lapissea.dfs.inspect.display.imgui;

import imgui.ImGui;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiDockNodeFlags;
import imgui.flag.ImGuiHoveredFlags;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;

/**
 * Blender like Ctrl+Space maximizing
 */
public final class Panels{
	private Panels(){ }
	
	// NoBringToFrontOnFocus must not be here: ImGui creates such windows behind everything, under the dockspace host.
	private static final int MAXIMIZED_FLAGS = ImGuiWindowFlags.NoMove|ImGuiWindowFlags.NoResize|ImGuiWindowFlags.NoDocking|
	                                           ImGuiWindowFlags.NoCollapse|ImGuiWindowFlags.NoSavedSettings;
	
	private static String  maximized;
	private static boolean maximizedSubmitted;
	private static boolean togglePressed;
	private static boolean justMaximized;
	
	private static final ImBoolean MAXIMIZED_OPEN = new ImBoolean(true);
	
	public static String maximized(){ return maximized; }
	
	static void newFrame(){
		if(maximized != null && !maximizedSubmitted) maximized = null;
		maximizedSubmitted = false;
		
		var io = ImGui.getIO();
		togglePressed = io.getKeyCtrl() && !io.getWantTextInput() && ImGui.isKeyPressed(ImGuiKey.Space, false);
		if(togglePressed && maximized != null){
			maximized = null;
			togglePressed = false;
		}
		
		var viewport = ImGui.getMainViewport();
		ImGui.dockSpaceOverViewport(viewport.getID(), viewport, maximized != null? ImGuiDockNodeFlags.KeepAliveOnly|ImGuiDockNodeFlags.PassthruCentralNode : 0);
	}
	
	public static void nestedWindow(String title, Runnable body){
		if(maximized != null) return;
		ImGui.begin(title);
		try{
			body.run();
		}finally{
			ImGui.end();
		}
	}
	
	public static boolean window(String title, Runnable body){
		return window(title, null, 0, body);
	}
	public static boolean window(String title, ImBoolean open, Runnable body){
		return window(title, open, 0, body);
	}
	public static boolean window(String title, ImBoolean open, int flags, Runnable body){
		return window(title, open, flags, 0, 0, body);
	}
	public static boolean window(String title, ImBoolean open, int flags, float defaultWidth, float defaultHeight, Runnable body){
		boolean isMax = title.equals(maximized);
		if(maximized != null && !isMax) return false;
		
		var id = title;
		if(isMax){
			maximizedSubmitted = true;
			var viewport = ImGui.getMainViewport();
			ImGui.setNextWindowViewport(viewport.getID());
			ImGui.setNextWindowPos(viewport.getWorkPosX(), viewport.getWorkPosY());
			ImGui.setNextWindowSize(viewport.getWorkSizeX(), viewport.getWorkSizeY());
			
			flags |= MAXIMIZED_FLAGS;
			
			if(justMaximized){
				justMaximized = false;
				ImGui.setNextWindowFocus();
			}
			id = title + "###maximized:" + title;
		}else if(defaultWidth>0 && defaultHeight>0){
			ImGui.setNextWindowSize(defaultWidth, defaultHeight, ImGuiCond.FirstUseEver);
		}
		
		ImBoolean shownOpen = open;
		if(isMax && open != null){
			MAXIMIZED_OPEN.set(true);
			shownOpen = MAXIMIZED_OPEN;
		}
		
		boolean visible = shownOpen == null? ImGui.begin(id, flags) : ImGui.begin(id, shownOpen, flags);
		if(isMax && !MAXIMIZED_OPEN.get()){
			MAXIMIZED_OPEN.set(true);
			maximized = null;
		}
		
		try{
			if(togglePressed && ImGui.isWindowHovered(ImGuiHoveredFlags.RootAndChildWindows)){
				togglePressed = false;
				maximized = isMax? null : title;
				maximizedSubmitted = maximized != null;
				justMaximized = maximized != null;
			}
			
			if(visible) body.run();
		}finally{
			ImGui.end();
		}
		return visible;
	}
}
