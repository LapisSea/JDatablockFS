package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.tools.DrawUtils.Rect;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Random;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class GridCameraTest{
	@Test
	public void zoomKeepsCursorByteAndPanUsesInverseCoordinates(){
		var  camera = new GridCamera();
		var  size   = new Extent2D(800, 600);
		var  grid   = new GridUtils.ByteGridSize(100, 8, size);
		long index  = camera.view().byteIndex(grid, 203.75, 307.25, 7500);
		camera.zoom(10, 203.75, 307.25, size);
		settle(camera, size);
		assertEquals(camera.view().sceneX(203.75), 203.75, 0.0001);
		assertEquals(camera.view().sceneY(307.25), 307.25, 0.0001);
		assertEquals(camera.view().byteIndex(grid, 203.75, 307.25, 7500), index);
		var before = camera.view();
		camera.pan(-50, -30, size);
		assertEquals(camera.view().byteIndex(grid, 153.75, 277.25, 7500), index);
		assertEquals(camera.view().scale(), before.scale());
		camera.zoom(-1000, 203.75, 307.25, size);
		settle(camera, size);
		assertEquals(camera.view(), GridCamera.View.IDENTITY);
		camera.zoom(1000, 400, 300, size);
		settle(camera, size);
		assertEquals(camera.view().scale(), 65536F);
		camera.reset();
		assertEquals(camera.view(), GridCamera.View.IDENTITY);
	}
	@Test
	public void zoomEasesSmoothlyTowardsTargetKeepingAnchor(){
		var camera = new GridCamera();
		var size   = new Extent2D(800, 600);
		camera.zoom(10, 203.75, 307.25, size);
		assertEquals(camera.view(), GridCamera.View.IDENTITY, "zoom must only move the target view");
		assertTrue(camera.animating());
		double prevScale = 1;
		for(int i = 0; i<1000 && camera.animating(); i++){
			camera.ease(0.01, size);
			var view = camera.view();
			assertTrue(view.scale()>=prevScale, "scale must ease monotonically");
			prevScale = view.scale();
			assertTrue(view.scale()<=Math.pow(1.2, 10)+0.001, "scale must not overshoot: "+view.scale());
			assertEquals(view.sceneX(203.75), 203.75, 0.001);
			assertEquals(view.sceneY(307.25), 307.25, 0.001);
		}
		assertFalse(camera.animating());
		assertEquals(prevScale, Math.pow(1.2, 10), 1e-3);
	}
	private static void settle(GridCamera camera, Extent2D size){
		for(int i = 0; i<10 && camera.animating(); i++) camera.ease(1, size);
		assertFalse(camera.animating());
	}
	@Test
	public void hitTestingRejectsEdgesAndIncompleteLastRow(){
		var size = new Extent2D(100, 100);
		var grid = new GridUtils.ByteGridSize(10, 10, size);
		var view = new GridCamera.View(4, -100, -100);
		assertEquals(view.byteIndex(grid, 0, 0, 33), 22L);
		assertEquals(view.byteIndex(grid, 20, 20, 33), -1L);
		assertEquals(GridCamera.View.IDENTITY.byteIndex(grid, -0.1, 0, 33), -1L);
		assertEquals(GridCamera.View.IDENTITY.byteIndex(grid, 100, 0, 33), -1L);
		assertEquals(GridCamera.View.IDENTITY.byteIndex(grid, 0, 40, 33), -1L);
	}
	@Test
	public void bvhViewportQueriesRetainAllBoundsAfterRepeatedReflow(){
		var bounds     = new RectSet();
		var rectangles = new ArrayList<Rect>();
		var random     = new Random(23);
		for(int i = 0; i<1500; i++){
			var rect = Rect.ofWH(random.nextFloat()*800, random.nextFloat()*600, 1 + random.nextFloat()*10, 1 + random.nextFloat()*10);
			rectangles.add(rect);
			bounds.add(rect);
			bounds.overlaps(Rect.ofWH(-100, -100, 1, 1));
		}
		for(var rect : rectangles) assertTrue(bounds.overlaps(rect), "BVH lost " + rect);
		for(int i = 0; i<500; i++){
			var camera = new GridCamera();
			var size   = new Extent2D(800, 600);
			camera.zoom(30, random.nextFloat()*800, random.nextFloat()*600, size);
			settle(camera, size);
			var visible = camera.view().visibleArea(size);
			assertEquals(bounds.overlaps(visible), rectangles.stream().anyMatch(r -> r.overlaps(visible)));
		}
	}
}
