package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.renderers.BezierCurveRes;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.DrawUtilsVK;
import com.lapissea.dfs.tools.DrawUtils.Range;
import com.lapissea.iterableplus.Match.Some;
import org.joml.Vector2f;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

public final class GridPresentation{
	public record HoverFill(Range range, Col color){ }
	
	private record FillKey(long priority, int serial) implements Comparable<FillKey>{
		@Override
		public int compareTo(FillKey other){
			int cmp = Long.compare(priority, other.priority);
			return cmp == 0? Integer.compare(serial, other.serial) : cmp;
		}
	}
	
	private record FillEvent(FillKey key, Col color, boolean start){ }
	
	static List<HoverFill> hoverFills(List<RangeMessageSpace.Message> messages, long dataSize){
		var events = new TreeMap<Long, List<FillEvent>>();
		
		int serial = 0;
		for(var message : messages){
			Col         color;
			List<Range> ranges;
			switch(message.hoverEffect()){
				case RangeMessageSpace.HoverEffect.None ignored -> { continue; }
				case RangeMessageSpace.HoverEffect.Outline effect -> {
					color = effect.color();
					ranges = List.of(message.range());
				}
				case RangeMessageSpace.HoverEffect.MultiOutline effect -> {
					color = effect.color();
					ranges = effect.ranges();
				}
			}
			
			for(var range : ranges){
				long from = Math.max(0, range.from()), to = Math.min(dataSize, range.to());
				if(from>=to) continue;
				var key = new FillKey(message.id(), serial++);
				events.computeIfAbsent(from, ignored -> new ArrayList<>()).add(new FillEvent(key, color, true));
				events.computeIfAbsent(to, ignored -> new ArrayList<>()).add(new FillEvent(key, color, false));
			}
		}
		
		var  active   = new TreeMap<FillKey, Col>();
		var  result   = new ArrayList<HoverFill>();
		long previous = 0;
		
		for(var entry : events.entrySet()){
			long at = entry.getKey();
			if(previous<at && !active.isEmpty()){
				var color = active.lastEntry().getValue();
				
				if(!result.isEmpty() && result.getLast().range().to() == previous && result.getLast().color().equals(color)){
					var last = result.removeLast();
					result.add(new HoverFill(new Range(last.range().from(), at), color));
				}else{
					result.add(new HoverFill(new Range(previous, at), color));
				}
			}
			for(var event : entry.getValue()){
				if(event.start()){
					active.put(event.key(), event.color());
				}else{
					active.remove(event.key());
				}
			}
			
			previous = at;
		}
		
		return result;
	}
	
	public static void renderHoverFills(PrimitiveBuffer target, GridUtils.ByteGridSize grid, List<RangeMessageSpace.Message> messages, long dataSize){
		var mesh = new Geometry.IndexedMesh(new VertexBuilder(), new IndexBuilder());
		
		for(var fill : hoverFills(messages, dataSize)){
			DrawUtilsVK.fillByteRange(grid, mesh, fill.color().a(0.2F), fill.range());
		}
		
		if(mesh.indices().elementSize()>0) target.renderMesh(mesh);
	}
	
	static List<Vector2f> pointerControls(GridUtils.ByteGridSize grid, GridScene.Pointer ptr){
		long  middle = ptr.from() + Math.max(0, ptr.size() - 1)/2;
		float center = ptr.size()>0? 0.5F : 0;
		if(ptr.size()>0 && ptr.size()%2 == 0 && (middle + 1)%grid.bytesPerRow() != 0){
			center = 1;
		}
		
		var from = new Vector2f(middle%grid.bytesPerRow() + center, middle/grid.bytesPerRow() + 0.5F);
		var to   = new Vector2f(ptr.to()%grid.bytesPerRow() + 0.5F, ptr.to()/grid.bytesPerRow() + 0.5F);
		
		float   dir    = ptr.from()<ptr.to()? 1 : -1;
		boolean far    = Math.abs(from.y - to.y)>1;
		float   offset = far? Math.abs(from.y - to.y)/6 : 2;
		
		from.mul(grid.byteSize());
		to.mul(grid.byteSize());
		
		return List.of(
			from,
			pointerControl(from, dir*offset*grid.byteSize(), grid.canvasSize().height),
			pointerControl(to, (far? -1 : 1)*dir*offset*grid.byteSize(), grid.canvasSize().height),
			to
		);
	}
	
	private static Vector2f pointerControl(Vector2f endpoint, float offset, float height){
		float y = endpoint.y + offset;
		if(y<0 || y>height) y = endpoint.y - offset;
		return new Vector2f(endpoint.x, Math.clamp(y, 0, height));
	}
	
	public enum Emphasis{NONE, CHUNK, FOCUS}
	
	static final int CHUNK_LABEL_LIMIT = 12;
	
	static void renderPointer(PrimitiveBuffer target, GridUtils.ByteGridSize grid, GridScene.Pointer ptr, Emphasis emphasis, float zoom){
		renderPointer(target, grid, ptr, emphasis, zoom, 1, true);
	}
	static void renderPointer(PrimitiveBuffer target, GridUtils.ByteGridSize grid, GridScene.Pointer ptr, Emphasis emphasis, float zoom, float widthScale, boolean label){
		var   controls  = pointerControls(grid, ptr);
		float baseWidth = grid.byteSize()/32*ptr.widthFactor();
		float baseAlpha = ptr.color().a()*0.7F;
		
		var color = switch(emphasis){
			case NONE, CHUNK -> ptr.color().a(baseAlpha);
			case FOCUS -> ptr.color().mix(Col.WHITE, 0.35F).a(0.95F);
		};
		
		float width = switch(emphasis){
			case NONE -> baseWidth;
			case CHUNK -> Math.max(1/zoom, baseWidth*1.6F);
			case FOCUS -> Math.max(1/zoom, Math.min(1.5F/zoom, baseWidth));
		}*widthScale;
		
		target.renderLine(new Path.BezierCurve(controls, width, color, 40));
		
		if(ptr.size()>1 && ptr.from()/grid.bytesPerRow() == (ptr.from() + ptr.size() - 1)/grid.bytesPerRow()){
			var a = new Vector2f((ptr.from()%grid.bytesPerRow() + 0.5F)*grid.byteSize(), (ptr.from()/grid.bytesPerRow() + 0.5F)*grid.byteSize());
			var b = new Vector2f(a).add((ptr.size() - 1)*grid.byteSize(), 0);
			
			target.renderLine(new Path.PointsLine(List.of(a, b), width*0.5F, color.a(color.a()*0.4F), false));
		}
		
		var   curve     = new BezierCurveRes(controls);
		float arrowSize = emphasis == Emphasis.FOCUS? Math.max(4/zoom, grid.byteSize()*0.35F) : grid.byteSize()*0.35F;
		
		for(float t : new float[]{0.5F, 0.85F}){
			var tip       = curve.eval(t, null);
			var direction = curve.eval(Math.min(1, t + 0.01F), null).sub(curve.eval(t - 0.01F, null));
			if(direction.lengthSquared()<0.000001F) continue;
			
			direction.normalize();
			
			var back = new Vector2f(tip).sub(new Vector2f(direction).mul(arrowSize));
			var side = new Vector2f(-direction.y, direction.x).mul(arrowSize*0.5F);
			
			target.renderLine(new Path.PointsLine(List.of(new Vector2f(back).add(side), tip, new Vector2f(back).sub(side)), width, color, true));
		}
		
		if(label && emphasis != Emphasis.NONE && !ptr.message().isBlank()){
			boolean focus  = emphasis == Emphasis.FOCUS;
			var     mid    = curve.eval(0.5F, null);
			float   height = focus? Math.max(15/zoom, grid.byteSize()*0.3F) : Math.max(11/zoom, grid.byteSize()*0.2F);
			var     area   = new GridRect(mid.x - 160/zoom, mid.y - height*1.5F, 320/zoom, height);
			var     tColor = focus? color : ptr.color().mix(Col.WHITE, 0.2F).a(0.85F);
			
			if(GridUtils.stringDrawIn(target.getFontRender(), ptr.message(), area, tColor, height, false) instanceof Some(var draw)){
				target.renderFont(draw, draw.withOutline(Col.BLACK.a(focus? 0.8F : 0.6F), 1.5F));
			}
		}
	}
	
	static void renderFieldLabel(PrimitiveBuffer target, GridRect area, Col color, float byteSize, String name, String value, String shortValue){
		var font = target.getFontRender();
		if(value == null){
			drawLabel(target, name, area, color, byteSize);
			return;
		}
		
		float  height   = byteSize*0.8F;
		String combined = name + ": " + value;
		
		if(font.getStringBounds(combined, height).width()>area.width()) combined = name + ": " + shortValue;
		if(font.getStringBounds(combined, height).width()<=area.width()){
			drawLabel(target, combined, area, color, height);
			return;
		}
		
		float nameHeight = area.height()*0.35F;
		drawLabel(target, name, new GridRect(area.x(), area.y(), area.width(), nameHeight), color, byteSize*0.4F);
		var valueArea = new GridRect(area.x(), area.y() + nameHeight, area.width(), area.height() - nameHeight);
		
		drawLabel(target, font.getStringBounds(value, height).width()>area.width()? shortValue : value, valueArea, color, height);
	}
	
	private static void drawLabel(PrimitiveBuffer target, String text, GridRect area, Col color, float height){
		var finalCol = color.mix(Col.WHITE, 0.2F).a(1);
		
		if(GridUtils.stringDrawIn(target.getFontRender(), text, area, finalCol, height, false, false) instanceof Some(var draw)){
			target.renderFont(draw, draw.withOutline(Col.BLACK.a(0.5F), 1.5F));
		}
	}
}
