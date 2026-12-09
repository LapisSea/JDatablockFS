package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.graph.ObjectGraph;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.renderers.MsdfFontRender;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.CommandBuffer;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import imgui.ImGui;
import imgui.type.ImInt;
import org.joml.Vector4f;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

final class GraphCanvas{
	
	private static final int[] QUAD              = {0, 2, 1, 0, 3, 2};
	private static final int[] QUAD_REVERSED     = {0, 1, 2, 0, 2, 3};
	private static final int[] TRIANGLE          = {0, 2, 1};
	private static final int[] TRIANGLE_REVERSED = {0, 1, 2};
	private static final int   SEGMENTS          = 24;
	
	private final BackbufferView                     view;
	private final MultiRendererBuffer                renderer;
	private final MultiRendererBuffer.RenderResource resource = new MultiRendererBuffer.RenderResource();
	
	GraphCanvas(VulkanCore core, ImInt sampleEnumIndex) throws VulkanCodeException{
		view = new BackbufferView(core, sampleEnumIndex, new Vector4f(0.08F, 0.09F, 0.11F, 1));
		renderer = new MultiRendererBuffer(core);
	}
	
	void draw(
		DeviceGC deviceGC, TextureRegistry.Scope tScope,
		ObjectGraph graph, ObjectGraph.View graphView,
		Set<ObjectGraph.Bubble> highlighted,
		float originX, float originY, int width, int height
	){
		view.update(deviceGC, tScope, width, height, true, (gc, cmd, size) -> {
			paint(gc, cmd, size, graph, graphView, highlighted);
		});
		ImGui.getWindowDrawList().addImage(
			view.imageID(),
			originX, originY, originX + width, originY + height,
			0, 0, view.uvWidth(), view.uvHeight()
		);
	}
	
	private void paint(
		DeviceGC gc, CommandBuffer cmd, Extent2D size,
		ObjectGraph graph, ObjectGraph.View graphView, Set<ObjectGraph.Bubble> highlighted
	) throws VulkanCodeException{
		var tokens = buildTokens(renderer.getFontRender(), graph, graphView, highlighted, ImGui.getFontSize());
		resource.reset();
		var token = renderer.upload(resource, tokens, gc);
		renderer.submit(new GridUtils.ByteGridSize(1, 1, size), size, token, cmd, gc);
	}
	
	static MultiRendererBuffer.TokenBuilder buildTokens(
		PrimitiveBuffer.FontRednerer fontRender, ObjectGraph graph, ObjectGraph.View graphView,
		Set<ObjectGraph.Bubble> highlighted, float fontSize
	){
		int nodes = graph.nodeCount() + graph.retiring().size();
		
		var mesh   = new Geometry.IndexedMesh(new VertexBuilder(nodes*16 + 64), new IndexBuilder(Math.max(2, nodes*24 + 96)));
		var labels = new ArrayList<MsdfFontRender.StringDraw>();
		
		for(var retiring : graph.retiring()){
			addNode(mesh, labels, graph, retiring, true, graphView, highlighted, fontSize);
		}
		addNode(mesh, labels, graph, graph.root(), false, graphView, highlighted, fontSize);
		
		var tokens = new MultiRendererBuffer.TokenBuilder(fontRender);
		if(mesh.verts().size()>0){
			tokens.renderMesh(mesh);
		}
		if(!labels.isEmpty()){
			tokens.renderFont(labels);
		}
		
		return tokens;
	}
	
	private static void addNode(
		Geometry.IndexedMesh mesh, List<MsdfFontRender.StringDraw> labels,
		ObjectGraph graph, ObjectGraph.Bubble node,
		boolean retiring, ObjectGraph.View graphView, Set<ObjectGraph.Bubble> highlighted, float font
	){
		float x      = (float)node.x(), y = (float)node.y();
		float alpha  = retiring? Math.max(0, node.age()) : 1;
		int   color  = color(node.color(), alpha);
		float radius = node.radius(graph.zoom());
		
		for(var child : node.children()){
			if(!child.placed()) continue;
			
			float cx       = (float)child.x(), cy = (float)child.y();
			float dx       = cx - x, dy = cy - y;
			float distance = (float)Math.hypot(dx, dy);
			
			float lineWidth = Math.clamp(node.age()*graph.zoom(), 1, 6);
			if(highlighted.contains(child)){
				lineWidth *= 2;
			}
			
			if(distance>1){
				float ux = dx/distance, uy = dy/distance;
				if(child.count()>1){
					float off = lineWidth*1.5F, px = -uy*off, py = ux*off;
					line(mesh, color, x + px, y + py, cx + px, cy + py, lineWidth);
					line(mesh, color, x - px, y - py, cx - px, cy - py, lineWidth);
				}else{
					line(mesh, color, x, y, cx, cy, lineWidth);
				}
				
				float arrow = Math.min(distance/2.5F, Math.max(4, 15*graph.zoom()));
				float ax    = x + dx*0.7F, ay = y + dy*0.7F;
				
				triangle(
					mesh, color,
					ax, ay,
					ax - ux*arrow - uy*arrow/2, ay - uy*arrow + ux*arrow/2,
					ax - ux*arrow + uy*arrow/2, ay - uy*arrow - ux*arrow/2
				);
			}
			
			addNode(mesh, labels, graph, child, retiring, graphView, highlighted, font);
		}
		
		if(node == graph.root()){
			float ring = Math.max(0.5F, radius*0.2F);
			circle(mesh, color, x, y, radius);
			ringOutline(mesh, color(Color.WHITE, alpha), x, y, radius + ring*1.5F, ring);
		}else{
			quad(
				mesh, color,
				x - radius, y - radius,
				x + radius, y - radius,
				x + radius, y + radius,
				x - radius, y + radius
			);
		}
		
		if(!retiring){
			double distance = Math.hypot(node.x() - graphView.mouseX(), node.y() - graphView.mouseY());
			if(node == graph.root() || distance<150*graph.zoom()){
				labels.add(new MsdfFontRender.StringDraw(font, new Col(node.color()).a(alpha), node.label(), x + radius + 4, y + font*0.8F));
			}
		}
	}
	
	private static int color(Color color, float alpha){
		return new Col(color).a(alpha).toRGBAi4();
	}
	
	private static void quad(Geometry.IndexedMesh mesh, int color, float x0, float y0, float x1, float y1, float x2, float y2, float x3, float y3){
		var verts = mesh.verts();
		int off   = verts.size();
		verts.add(x0, y0, color);
		verts.add(x1, y1, color);
		verts.add(x2, y2, color);
		verts.add(x3, y3, color);
		mesh.indices().addOffset(clockwise(x0, y0, x1, y1, x2, y2)? QUAD : QUAD_REVERSED, off);
	}
	
	private static void triangle(Geometry.IndexedMesh mesh, int color, float x0, float y0, float x1, float y1, float x2, float y2){
		var verts = mesh.verts();
		int off   = verts.size();
		verts.add(x0, y0, color);
		verts.add(x1, y1, color);
		verts.add(x2, y2, color);
		mesh.indices().addOffset(clockwise(x0, y0, x1, y1, x2, y2)? TRIANGLE : TRIANGLE_REVERSED, off);
	}
	
	private static boolean clockwise(float x0, float y0, float x1, float y1, float x2, float y2){
		return (x1 - x0)*(y2 - y0) - (y1 - y0)*(x2 - x0)>0;
	}
	
	private static void line(Geometry.IndexedMesh mesh, int color, float ax, float ay, float bx, float by, float width){
		float dx  = bx - ax, dy = by - ay;
		float len = (float)Math.hypot(dx, dy);
		if(len<=0) return;
		float px = -dy/len*width/2, py = dx/len*width/2;
		quad(
			mesh, color,
			ax + px, ay + py,
			bx + px, by + py,
			bx - px, by - py,
			ax - px, ay - py
		);
	}
	
	private static void circle(Geometry.IndexedMesh mesh, int color, float x, float y, float radius){
		var verts  = mesh.verts();
		int center = verts.size();
		verts.add(x, y, color);
		for(int i = 0; i<SEGMENTS; i++){
			double a = Math.PI*2*i/SEGMENTS;
			verts.add(x + (float)Math.cos(a)*radius, y + (float)Math.sin(a)*radius, color);
		}
		var indices = mesh.indices();
		for(int i = 0; i<SEGMENTS; i++){
			indices.addOffset(new int[]{0, 1 + (i + 1)%SEGMENTS, 1 + i}, center);
		}
	}
	
	private static void ringOutline(Geometry.IndexedMesh mesh, int color, float x, float y, float radius, float thickness){
		float inner = radius - thickness/2, outer = radius + thickness/2;
		for(int i = 0; i<SEGMENTS; i++){
			double a0 = Math.PI*2*i/SEGMENTS, a1 = Math.PI*2*(i + 1)/SEGMENTS;
			float  c0 = (float)Math.cos(a0), s0 = (float)Math.sin(a0), c1 = (float)Math.cos(a1), s1 = (float)Math.sin(a1);
			quad(
				mesh, color,
				x + c0*inner, y + s0*inner,
				x + c0*outer, y + s0*outer,
				x + c1*outer, y + s1*outer,
				x + c1*inner, y + s1*inner
			);
		}
	}
	
	void destroy() throws VulkanCodeException{
		resource.destroy();
		renderer.destroy();
		view.destroy();
	}
}
