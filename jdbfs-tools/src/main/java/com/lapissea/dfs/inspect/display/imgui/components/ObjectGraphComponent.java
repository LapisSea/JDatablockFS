package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.DisplaySettings;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.graph.ObjectGraph;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.imgui.UIComponent;
import imgui.ImGui;
import imgui.ImGuiListClipper;
import imgui.callback.ImListClipperCallback;
import imgui.flag.ImGuiButtonFlags;
import imgui.flag.ImGuiChildFlags;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;
import imgui.type.ImInt;

import java.util.HashSet;
import java.util.Set;

public final class ObjectGraphComponent implements UIComponent{
	
	private final ImBoolean                open;
	private       SessionSetView.FrameData displayedFrame;
	
	private final ObjectGraph graph      = new ObjectGraph();
	private final ImInt       groupLimit = new ImInt(ObjectGraph.DEFAULT_GROUP_LIMIT);
	private final ImInt       limitEdit  = new ImInt(ObjectGraph.DEFAULT_GROUP_LIMIT);
	
	private static final String             SUMMARY_POPUP = "##graphSummary";
	private              ObjectGraph.Bubble listed;
	
	/// Draws the graph, null when there is no Vulkan to draw with
	private final GraphCanvas canvas;
	
	private DeviceGC              frameGC;
	private TextureRegistry.Scope frameScope;
	
	/// Without Vulkan, the graph is processed and laid out but not drawn
	public ObjectGraphComponent(ImBoolean open){
		this.open = open;
		canvas = null;
	}
	public ObjectGraphComponent(VulkanCore core, ImBoolean open, ImInt sampleEnumIndex) throws VulkanCodeException{
		this.open = open;
		canvas = new GraphCanvas(core, sampleEnumIndex);
	}
	
	public SessionSetView.FrameData displayedFrame(){
		return displayedFrame;
	}
	public ObjectGraph graph(){
		return graph;
	}
	
	public void bindSettings(DisplaySettings settings){
		settings.bind("objectGraph.groupLimit", groupLimit);
		
		groupLimit.set(Math.max(0, groupLimit.get()));
		limitEdit.set(groupLimit.get());
		
		graph.setGroupLimit(groupLimit.get());
	}
	
	public void setFrameData(SessionSetView.FrameData frame){
		graph.setFrameData(frame);
	}
	
	@Override
	public void imRender(DeviceGC deviceGC, TextureRegistry.Scope tScope){
		displayedFrame = null;
		
		if(!open.get()){
			graph.releaseDrag();
			graph.hoveredEdge = null;
			return;
		}
		
		frameGC = deviceGC;
		frameScope = tScope;
		boolean visible = Panels.window("Object graph", open, 0, 800, 600, this::renderContent);
		
		if(!visible){
			graph.releaseDrag();
			graph.hoveredEdge = null;
		}
	}
	
	private void renderContent(){
		{
			if(!open.get()){
				graph.releaseDrag();
				graph.hoveredEdge = null;
				return;
			}
			
			if(ImGui.button("Reset layout")) graph.resetLayout();
			ImGui.sameLine();
			
			if(ImGui.checkbox("Frozen", graph.frozen())) graph.setFrozen(!graph.frozen());
			ImGui.sameLine();
			
			ImGui.setNextItemWidth(ImGui.getFontSize()*4);
			
			ImGui.inputInt("Max children", limitEdit, 0, 0);
			if(ImGui.isItemDeactivatedAfterEdit()){
				groupLimit.set(Math.max(0, limitEdit.get()));
				limitEdit.set(groupLimit.get());
				graph.setGroupLimit(groupLimit.get());
			}else if(!ImGui.isItemActive()){
				limitEdit.set(groupLimit.get());
			}
			
			if(ImGui.isItemHovered()){
				ImGui.setTooltip("Children shown per node, 0 = no summarization");
			}
			ImGui.sameLine();
			
			ImGui.text("Middle drag: move nodes | Hold right: spread nearby nodes | F: freeze layout");
			
			if(graph.error() != null) ImGui.textWrapped("Unable to read graph: " + graph.error());
			if(graph.truncated()) ImGui.text("Graph traversal limit reached");
			
			var origin = ImGui.getCursorScreenPos();
			int width  = (int)ImGui.getContentRegionAvailX(), height = (int)ImGui.getContentRegionAvailY();
			
			if(width<=0 || height<=0){
				graph.hoveredEdge = null;
				return;
			}
			
			ImGui.invisibleButton("##graphCanvas", width, height, ImGuiButtonFlags.MouseButtonMiddle|ImGuiButtonFlags.MouseButtonRight);
			
			if(!ImGui.isItemVisible()){
				graph.hoveredEdge = null;
				return;
			}
			
			boolean hovered = ImGui.isItemHovered();
			
			if(hovered && !ImGui.getIO().getWantTextInput() && ImGui.isKeyPressed(ImGuiKey.F, false)){
				graph.setFrozen(!graph.frozen());
			}
			
			boolean tracking = hovered || graph.dragged() != null;
			
			var mouse = ImGui.getMousePos();
			var view = new ObjectGraph.View(
				width, height,
				tracking? mouse.x - origin.x : -10000,
				tracking? mouse.y - origin.y : -10000,
				ImGui.isMouseDown(ImGuiMouseButton.Middle),
				hovered && ImGui.isMouseDown(ImGuiMouseButton.Right)
			);
			
			graph.advance(true, view, ImGui.getIO().getDeltaTime());
			
			displayedFrame = graph.processedFrame();
			
			var                node = hovered? hoveredNode(graph.root(), view, null) : null;
			ObjectGraph.Bubble edge = hovered? hoveredEdge(graph.root(), view, null, new double[]{Double.POSITIVE_INFINITY}) : null;
			
			graph.hoveredEdge = edge;
			
			var highlightedPath = highlightedPath(edge);
			var draw            = ImGui.getWindowDrawList();
			
			if(canvas != null && frameGC != null){
				canvas.draw(frameGC, frameScope, graph, view, highlightedPath, origin.x, origin.y, width, height);
			}else{
				draw.addRectFilled(origin.x, origin.y, origin.x + width, origin.y + height, ImGui.getColorU32(0.08F, 0.09F, 0.11F, 1));
			}
			
			draw.pushClipRect(origin.x, origin.y, origin.x + width, origin.y + height, true);
			try{
				draw.addText(
					origin.x + 8,
					origin.y + 8,
					ImGui.getColorU32(0.7F, 0.7F, 0.7F, 1),
					graph.nodeCount() + " nodes | movement: " + String.format("%.4f", graph.movement()) + " | zoom: " + String.format("%.4f", graph.zoom())
				);
				
				if(graph.frozen()){
					draw.addText(
						origin.x + 8,
						origin.y + 8 + ImGui.getTextLineHeightWithSpacing(),
						ImGui.getColorU32(0.55F, 0.8F, 1, 1),
						"Frozen (F to resume)"
					);
				}
			}finally{
				draw.popClipRect();
			}
			if(node != null){
				if(node.summary() != null && ImGui.isMouseClicked(ImGuiMouseButton.Left)){
					listed = node;
					ImGui.openPopup(SUMMARY_POPUP);
				}else showTooltip(node);
			}
			renderSummaryPopup();
		}
	}
	
	private void renderSummaryPopup(){
		ImGui.setNextWindowSize(560, 420, ImGuiCond.Appearing);
		if(!ImGui.beginPopup(SUMMARY_POPUP)) return;
		try{
			var summary = listed == null? null : listed.summary();
			if(summary == null){
				ImGui.closeCurrentPopup();
				return;
			}
			ImGui.text(listed.label() + ": " + summary.size() + " elements, " + listed.size() + " bytes");
			ImGui.separator();
			if(ImGui.beginChild("##summaryElements", 0, 0, ImGuiChildFlags.Borders, ImGuiWindowFlags.HorizontalScrollbar)){
				ImGuiListClipper.forEach(summary.size(), new ImListClipperCallback(){
					@Override
					public void accept(int i){
						ImGui.textUnformatted((i + 1) + ". " + summary.element().apply(i));
					}
				});
			}
			ImGui.endChild();
		}finally{
			ImGui.endPopup();
		}
	}
	
	private void showTooltip(ObjectGraph.Bubble node){
		ImGui.beginTooltip();
		try{
			ImGui.pushTextWrapPos(ImGui.getCursorPosX() + 400);
			try{
				ImGui.textWrapped(node.label() + " @" + node.address() + " (" + node.size() + " bytes)");
				ImGui.separator();
				ImGui.textWrapped(node.value());
				if(node.summary() != null){
					ImGui.separator();
					ImGui.textDisabled("Click to list all " + node.summary().size());
				}
			}finally{
				ImGui.popTextWrapPos();
			}
		}finally{
			ImGui.endTooltip();
		}
	}
	
	private ObjectGraph.Bubble hoveredEdge(ObjectGraph.Bubble node, ObjectGraph.View view, ObjectGraph.Bubble nearest, double[] bestDistance){
		for(var child : node.children()){
			if(!child.placed()) continue;
			
			double distance = distToSegment(view.mouseX(), view.mouseY(), node.x(), node.y(), child.x(), child.y());
			
			if(distance<bestDistance[0]){
				bestDistance[0] = distance;
				nearest = child;
			}
			
			nearest = hoveredEdge(child, view, nearest, bestDistance);
		}
		
		return nearest;
	}
	
	private static double distToSegment(double px, double py, double ax, double ay, double bx, double by){
		double dx    = bx - ax, dy = by - ay;
		double lenSq = dx*dx + dy*dy;
		if(lenSq == 0){
			return Math.hypot(px - ax, py - ay);
		}
		
		double t = Math.clamp(((px - ax)*dx + (py - ay)*dy)/lenSq, 0, 1);
		return Math.hypot(px - (ax + t*dx), py - (ay + t*dy));
	}
	
	private static Set<ObjectGraph.Bubble> highlightedPath(ObjectGraph.Bubble hoveredEdge){
		var path = new HashSet<ObjectGraph.Bubble>();
		
		for(var p = hoveredEdge; p != null; p = p.parent()){
			path.add(p);
		}
		return path;
	}
	
	private ObjectGraph.Bubble hoveredNode(ObjectGraph.Bubble node, ObjectGraph.View view, ObjectGraph.Bubble nearest){
		double distance = Math.hypot(node.x() - view.mouseX(), node.y() - view.mouseY());
		float  radius   = node.radius(graph.zoom());
		
		if(distance<Math.max(20, radius) && (nearest == null || distance<Math.hypot(nearest.x() - view.mouseX(), nearest.y() - view.mouseY()))){
			nearest = node;
		}
		for(var child : node.children()){
			if(child.placed()){
				nearest = hoveredNode(child, view, nearest);
			}
		}
		
		return nearest;
	}
	
	@Override
	public void unload(TextureRegistry.Scope tScope) throws VulkanCodeException{
		if(canvas != null) canvas.destroy();
	}
}
