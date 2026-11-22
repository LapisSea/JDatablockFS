package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.tools.DrawUtils.Rect;

public final class GridCamera{
	
	public record View(float scale, float x, float y){
		
		public static final View IDENTITY = new View(1, 0, 0);
		
		public double sceneX(double screenX){ return (screenX - x)/scale; }
		public double sceneY(double screenY){ return (screenY - y)/scale; }
		
		public Rect visibleArea(Extent2D size){
			return Rect.ofFromTo((float)sceneX(0), (float)sceneY(0), (float)sceneX(size.width), (float)sceneY(size.height));
		}
		
		public long byteIndex(GridUtils.ByteGridSize grid, double screenX, double screenY, long byteCount){
			double sx = sceneX(screenX), sy = sceneY(screenY);
			if(sx<0 || sy<0) return -1;
			
			long col = (long)Math.floor(sx/grid.byteSize()), row = (long)Math.floor(sy/grid.byteSize());
			if(col>=grid.bytesPerRow() || row>=Math.ceil(byteCount/(double)grid.bytesPerRow())){
				return -1;
			}
			
			long index = row*grid.bytesPerRow() + col;
			return index<byteCount? index : -1;
		}
	}
	
	private static final double MIN_SCALE = 1, MAX_SCALE = 65536, ZOOM_BASE = 1.2;
	private static final double EASE_SPEED = 14;
	
	private double scale = 1, x, y;
	private double targetScale = 1, targetX, targetY;
	private long lastUpdateNanos;
	
	public View view()        { return new View((float)scale, (float)x, (float)y); }
	public boolean animating(){ return scale != targetScale || x != targetX || y != targetY; }
	public void reset(){
		scale = targetScale = 1;
		x = targetX = y = targetY = 0;
	}
	public void zoom(double steps, double anchorX, double anchorY, Extent2D viewport){ zoom(steps, anchorX, anchorY, viewport, viewport); }
	public void zoom(double steps, double anchorX, double anchorY, Extent2D viewport, Extent2D canvas){
		double next = Math.max(MIN_SCALE, Math.min(MAX_SCALE, targetScale*Math.pow(ZOOM_BASE, steps)));
		targetX = anchorX - (anchorX - targetX)*next/targetScale;
		targetY = anchorY - (anchorY - targetY)*next/targetScale;
		targetScale = next;
		
		clampTarget(viewport, canvas);
	}
	
	public void pan(double dx, double dy, Extent2D viewport){ pan(dx, dy, viewport, viewport); }
	public void pan(double dx, double dy, Extent2D viewport, Extent2D canvas){
		x += dx;
		y += dy;
		targetX += dx;
		targetY += dy;
		
		clamp(viewport, canvas);
		clampTarget(viewport, canvas);
	}
	
	public void scroll(double dy, Extent2D viewport, Extent2D canvas){
		targetY += dy;
		clampTarget(viewport, canvas);
	}
	
	public void update(Extent2D viewport){ update(viewport, viewport); }
	public void update(Extent2D viewport, Extent2D canvas){
		long   now = System.nanoTime();
		double dt  = lastUpdateNanos == 0? 0 : Math.min(0.1, (now - lastUpdateNanos)*1E-9);
		lastUpdateNanos = now;
		ease(dt, viewport, canvas);
	}
	
	void ease(double dt, Extent2D viewportAndCanvas){ ease(dt, viewportAndCanvas, viewportAndCanvas); }
	void ease(double dt, Extent2D viewport, Extent2D canvas){
		if(animating() && dt>0){
			double ease      = 1 - Math.exp(-EASE_SPEED*dt);
			double scaleNext = scale == targetScale? targetScale : scale*Math.pow(targetScale/scale, ease);
			double fraction  = scale == targetScale? ease : (scaleNext - scale)/(targetScale - scale);
			
			x += (targetX - x)*fraction;
			y += (targetY - y)*fraction;
			scale = scaleNext;
			
			if(Math.abs(targetScale - scale)<=1e-4*targetScale && Math.abs(targetX - x)<0.05 && Math.abs(targetY - y)<0.05){
				scale = targetScale;
				x = targetX;
				y = targetY;
			}
		}
		
		clamp(viewport, canvas);
		clampTarget(viewport, canvas);
	}
	private void clamp(Extent2D viewport, Extent2D canvas){
		x = Math.max(viewport.width - canvas.width*scale, Math.min(0, x));
		y = Math.max(viewport.height - canvas.height*scale, Math.min(0, y));
	}
	private void clampTarget(Extent2D viewport, Extent2D canvas){
		targetX = Math.max(viewport.width - canvas.width*targetScale, Math.min(0, targetX));
		targetY = Math.max(viewport.height - canvas.height*targetScale, Math.min(0, targetY));
	}
}
