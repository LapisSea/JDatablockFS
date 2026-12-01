package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.DisplaySettings;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.graph.ObjectGraph;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.imgui.UIComponent;
import imgui.ImDrawList;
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

import java.awt.Color;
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
	
	public ObjectGraphComponent(ImBoolean open){ this.open = open; }
	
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
			
			draw.pushClipRect(origin.x, origin.y, origin.x + width, origin.y + height, true);
			
			try{
				draw.addRectFilled(origin.x, origin.y, origin.x + width, origin.y + height, ImGui.getColorU32(0.08F, 0.09F, 0.11F, 1));
				
				for(var retiring : graph.retiring()){
					drawNode(draw, retiring, origin.x, origin.y, true, view, highlightedPath);
				}
				
				drawNode(draw, graph.root(), origin.x, origin.y, false, view, highlightedPath);
				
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
	
	private void drawNode(ImDrawList draw, ObjectGraph.Bubble node, float ox, float oy, boolean retiring, ObjectGraph.View view, Set<ObjectGraph.Bubble> highlightedPath){
		float x      = ox + (float)node.x(), y = oy + (float)node.y();
		float alpha  = retiring? Math.max(0, node.age()) : 1;
		int   color  = color(node.color(), alpha);
		float radius = node.radius(graph.zoom());
		
		for(var child : node.children()){
			if(!child.placed()) continue;
			
			float cx        = ox + (float)child.x(), cy = oy + (float)child.y();
			float dx        = cx - x, dy = cy - y;
			float distance  = (float)Math.hypot(dx, dy);
			float lineWidth = Math.clamp(node.age()*graph.zoom(), 1, 6);
			
			if(highlightedPath.contains(child)) lineWidth *= 2;
			
			if(child.count()>1 && distance>1){
				float off = lineWidth*1.5F, px = -dy/distance*off, py = dx/distance*off;
				draw.addLine(x + px, y + py, cx + px, cy + py, color, lineWidth);
				draw.addLine(x - px, y - py, cx - px, cy - py, color, lineWidth);
			}else{
				draw.addLine(x, y, cx, cy, color, lineWidth);
			}
			
			if(distance>1){
				float arrow = Math.min(distance/2.5F, Math.max(4, 20*graph.zoom())), ux = dx/distance, uy = dy/distance;
				float ax    = x + dx*0.7F, ay = y + dy*0.7F;
				
				draw.addTriangleFilled(
					ax, ay, ax - ux*arrow - uy*arrow/2, ay - uy*arrow + ux*arrow/2,
					ax - ux*arrow + uy*arrow/2, ay - uy*arrow - ux*arrow/2, color
				);
			}
			drawNode(draw, child, ox, oy, retiring, view, highlightedPath);
		}
		
		if(node == graph.root()){
			float ring = Math.max(0.5F, radius*0.2F);
			
			draw.addCircleFilled(x, y, radius, color, 24);
			draw.addCircle(x, y, radius + ring*1.5F, color(Color.WHITE, alpha), 24, ring);
		}else{
			draw.addRectFilled(x - radius, y - radius, x + radius, y + radius, color, 3);
		}
		
		if(!retiring){
			double distance = Math.hypot(node.x() - view.mouseX(), node.y() - view.mouseY());
			if(node == graph.root() || distance<150*graph.zoom()){
				draw.addText(x + radius + 4, y, color, node.label());
			}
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
	
	private static int color(Color color, float alpha){
		return ImGui.getColorU32(color.getRed()/255F, color.getGreen()/255F, color.getBlue()/255F, alpha);
	}
	
	@Override
	public void unload(TextureRegistry.Scope tScope){ }
}
