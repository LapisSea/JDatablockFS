package com.lapissea.dfs.inspect.display.primitives;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.tools.DrawUtils.Range;
import org.joml.Vector2f;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

public class CyclicLineTest{
	@Test
	public void closingCornerHasFullWidthMiterAndSharedVertices(){
		var points = List.of(new Vector2f(0, 0), new Vector2f(10, 0), new Vector2f(10, 10), new Vector2f(0, 10));
		for(int start = 0; start<4; start++){
			var rotated = new ArrayList<Vector2f>();
			for(int i = 0; i<4; i++) rotated.add(points.get((start + i)%4));
			var line = new Path.PointsLine(rotated, 2, Col.WHITE, true, true);
			var mesh = Geometry.generateThickLineMesh(line);
			assertEquals(mesh.verts().size(), 8);
			assertEquals(mesh.indices().elementSize(), 24);
			for(int i = 0; i<4; i++){
				var corner = rotated.get(i);
				for(int side = 0; side<2; side++){
					var vertex = mesh.verts().getPos(i*2 + side);
					assertEquals(Math.abs(vertex.x - corner.x), 1F, 0.00001F);
					assertEquals(Math.abs(vertex.y - corner.y), 1F, 0.00001F);
				}
			}
			var indices = mesh.indices().iterator();
			int count   = 0;
			while(indices.hasNext()){
				int index = indices.nextInt();
				assertTrue(index>=0 && index<8);
				if(count++>=18) assertTrue(index<2 || index>=6, "Closing quad reuses first and last corner vertices");
			}
		}
	}
	@Test
	public void byteOutlinesUseUniqueCornersAndClosedTopology(){
		var grid = new GridUtils.ByteGridSize(10, 20, new Extent2D(200, 200));
		for(var range : List.of(Range.fromSize(2, 1), Range.fromSize(2, 6), Range.fromSize(8, 25))){
			var outlines = GridUtils.outlineByteRange(Col.WHITE, grid, range, 2);
			assertFalse(outlines.isEmpty());
			for(var line : outlines){
				assertTrue(line.cyclic());
				assertNotEquals(line.points().getFirst(), line.points().getLast());
				var mesh = Geometry.generateThickLineMesh(line);
				assertEquals(mesh.indices().elementSize(), line.points().size()*6);
				for(int i = 0; i<mesh.verts().size(); i++) assertTrue(mesh.verts().getPos(i).isFinite());
			}
		}
	}
	@Test
	public void openLinesKeepEndCapsAndLegacyClosedListsAreNormalized(){
		var points = List.of(new Vector2f(0, 0), new Vector2f(10, 0), new Vector2f(10, 10));
		var open   = new Path.PointsLine(points, 2, Col.WHITE, true);
		assertFalse(open.cyclic());
		assertEquals(Geometry.generateThickLineMesh(open).indices().elementSize(), 12);
		var legacy = new ArrayList<>(points);
		legacy.add(new Vector2f(points.getFirst()));
		var closed = new Path.PointsLine(legacy, 2, Col.WHITE, true, true);
		assertEquals(closed.points().size(), 3);
		assertEquals(Geometry.generateThickLineMesh(closed).indices().elementSize(), 18);
		assertEquals(new Path.PointsLine(List.of(), 2, Col.WHITE, true, true).calculateMeshSize().vertCount(), 0);
	}
}
