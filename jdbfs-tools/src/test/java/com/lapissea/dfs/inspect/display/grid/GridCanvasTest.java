package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.iterableplus.Match;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class GridCanvasTest{
	@Test
	public void computeFloorsBytePixelSizeAndOverflowsCanvasDownward(){
		var window = new Extent2D(1280, 720);
		var grid   = GridUtils.ByteGridSize.compute(window, 4L*1024*1024, Match.empty());
		
		assertTrue(grid.byteSize()>=GridUtils.ByteGridSize.MIN_BYTE_PIXELS, "byte pixel size floor violated: "+grid.byteSize());
		assertEquals(grid.bytesPerRow(), 426);//floor(1280/3), widest row that keeps bytes at least MIN_BYTE_PIXELS wide
		assertTrue(grid.canvasSize().height>window.height, "canvas must overflow downward");
		long rows = (long)Math.ceil(4L*1024*1024/(double)grid.bytesPerRow());
		assertEquals(grid.canvasSize().height, (int)Math.ceil(rows*grid.byteSize()));
		assertEquals(grid.canvasSize().width, window.width);
	}
	@Test
	public void computeKeepsCanvasEqualToWindowWhenDataFits(){
		var window = new Extent2D(1280, 720);
		var grid   = GridUtils.ByteGridSize.compute(window, 1000, Match.empty());
		assertEquals(grid.canvasSize(), window);
		assertTrue(grid.byteSize()>=GridUtils.ByteGridSize.MIN_BYTE_PIXELS);
	}
	@Test
	public void computeUsesCustomMinimumBytePixelSize(){
		var window = new Extent2D(1280, 720);
		var grid   = GridUtils.ByteGridSize.compute(window, 100_000, 6F, Match.empty());
		assertTrue(grid.byteSize()>=6F, "custom floor violated: "+grid.byteSize());
		assertEquals(grid.bytesPerRow(), 213);//floor(1280/6)
		var fits = GridUtils.ByteGridSize.compute(window, 100, 32F, Match.empty());
		assertEquals(fits.canvasSize(), window);// small data fits even with a large minimum
	}
	@Test
	public void scrollEasesTargetWithinCanvasBounds(){
		var camera = new GridCamera();
		var size   = new Extent2D(800, 600);
		var canvas = new Extent2D(800, 2000);
		camera.scroll(-100, size, canvas);
		assertEquals(camera.view().y(), 0, 0.0001, "scroll must only move the target view");
		for(int i = 0; i<100 && camera.animating(); i++) camera.ease(1, size, canvas);
		assertEquals(camera.view().y(), -100, 0.01, "view must ease toward the scroll target");
		camera.scroll(-100000, size, canvas);
		for(int i = 0; i<100 && camera.animating(); i++) camera.ease(1, size, canvas);
		assertEquals(camera.view().y(), size.height - canvas.height, 0.01, "scroll must clamp at the canvas bottom");
	}
	@Test
	public void cameraClampsToCanvasLargerThanViewport(){
		var camera = new GridCamera();
		var size   = new Extent2D(800, 600);
		var canvas = new Extent2D(800, 1200);
		camera.pan(0, -2000, size, canvas);
		assertEquals(camera.view().y(), size.height - canvas.height, 0.0001, "cannot pan past canvas bottom at zoom 1");
		camera.pan(0, 2000, size, canvas);
		assertEquals(camera.view().y(), 0, 0.0001, "cannot pan past canvas top");
		
		camera.zoom(4, 400, 300, size, canvas);
		for(int i = 0; i<100 && camera.animating(); i++) camera.ease(1, size, canvas);
		double scale = camera.view().scale();
		assertTrue(scale>1.1, "zoom must still apply with canvas bounds");
		camera.pan(0, -100000, size, canvas);
		assertEquals(camera.view().y(), size.height - canvas.height*scale, 0.01, "pan clamp must follow the scaled canvas");
	}
}
