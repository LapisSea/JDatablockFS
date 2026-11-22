package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.chunk.Chunk;
import com.lapissea.dfs.core.chunk.FreeChunk;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.grid.read.BitMergerInspectRead;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.renderers.BezierCurveRes;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.NumberSize;
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.dfs.tools.DrawUtils.Range;
import org.joml.Vector2f;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.stream.StreamSupport;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

public class GridPresentationTest{
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c){ return true; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};
	private static final GridUtils.ByteGridSize       GRID = new GridUtils.ByteGridSize(16, 20, new Extent2D(320, 600));
	
	@Test
	public void hoveredPointersKeepThinScreenSpaceStrokes(){
		for(float zoom : new float[]{1, 4, 1000}){
			var target = new MultiRendererBuffer.TokenBuilder(FONT);
			GridPresentation.renderPointer(target, GRID, new GridScene.Pointer(2, 65, 4, Col.BLUE, "Reference", 2), GridPresentation.Emphasis.FOCUS, zoom);
			var lines = (PrimitiveBuffer.TokenSet.Lines)target.tokens().iterator().next();
			assertTrue(lines.paths().getFirst().toPoints().width()*zoom<=1.5F);
		}
	}
	
	@Test
	public void chunkHoverStaysCloseToBaseAppearance(){
		var ptr   = new GridScene.Pointer(2, 65, 4, Col.BLUE.a(0.5F), "Reference", 2);
		var base  = new MultiRendererBuffer.TokenBuilder(FONT);
		var chunk = new MultiRendererBuffer.TokenBuilder(FONT);
		GridPresentation.renderPointer(base, GRID, ptr, GridPresentation.Emphasis.NONE, 1);
		GridPresentation.renderPointer(chunk, GRID, ptr, GridPresentation.Emphasis.CHUNK, 1);
		var baseLine  = ((PrimitiveBuffer.TokenSet.Lines)base.tokens().iterator().next()).paths().getFirst().toPoints();
		var chunkLine = ((PrimitiveBuffer.TokenSet.Lines)chunk.tokens().iterator().next()).paths().getFirst().toPoints();
		assertTrue(chunkLine.width()>baseLine.width() && chunkLine.width()<=baseLine.width()*2, "Slightly wider");
		assertEquals(chunkLine.color(), baseLine.color(), "Keeps its own color, overlaying raises opacity");
		
		boolean labeled = false;
		for(var token : chunk.tokens()) labeled |= token instanceof PrimitiveBuffer.TokenSet.Strings;
		assertTrue(labeled);
		var unlabeled = new MultiRendererBuffer.TokenBuilder(FONT);
		GridPresentation.renderPointer(unlabeled, GRID, ptr, GridPresentation.Emphasis.CHUNK, 1, 1, false);
		for(var token : unlabeled.tokens()) assertFalse(token instanceof PrimitiveBuffer.TokenSet.Strings);
	}
	
	@Test
	public void hoverFillsRespectNestedPriorityAndDisjointRangesWithoutByteExpansion(){
		var parent = new RangeMessageSpace.Message("Parent", new Range(0, 1_000_000_000_000L), new RangeMessageSpace.HoverEffect.Outline(Col.BLUE, 2), 1);
		var child  = new RangeMessageSpace.Message("Child", new Range(10, 20), new RangeMessageSpace.HoverEffect.MultiOutline(Col.RED, 2, List.of(new Range(10, 20), new Range(30, 40))), 2);
		var fills  = GridPresentation.hoverFills(List.of(child, parent), 1_000_000_000_000L);
		assertEquals(fills, List.of(
			new GridPresentation.HoverFill(new Range(0, 10), Col.BLUE),
			new GridPresentation.HoverFill(new Range(10, 20), Col.RED),
			new GridPresentation.HoverFill(new Range(20, 30), Col.BLUE),
			new GridPresentation.HoverFill(new Range(30, 40), Col.RED),
			new GridPresentation.HoverFill(new Range(40, 1_000_000_000_000L), Col.BLUE)));
		assertEquals(GridPresentation.hoverFills(List.of(child, parent), 15).size(), 2);
	}
	
	@Test
	public void pointersAttachAtRangeCenterAndArrowheadsFollowBothDirections(){
		for(var ptr : List.of(new GridScene.Pointer(2, 65, 4, Col.BLUE, "Reference @ 65", 2),
		                      new GridScene.Pointer(65, 2, 3, Col.BLUE, "Reference @ 2", 2),
		                      new GridScene.Pointer(15, 65, 2, Col.BLUE, "Crossing row", 2))){
			var controls = GridPresentation.pointerControls(GRID, ptr);
			if(ptr.from() == 2) assertEquals(controls.getFirst(), new Vector2f(80, 10));
			assertTrue(controls.getFirst().isFinite());
			var target = new MultiRendererBuffer.TokenBuilder(FONT);
			GridPresentation.renderPointer(target, GRID, ptr, GridPresentation.Emphasis.FOCUS, 4);
			var paths = new ArrayList<Path>();
			for(var token : target.tokens()) if(token instanceof PrimitiveBuffer.TokenSet.Lines lines) paths.addAll(lines.paths());
			assertTrue(paths.size()>=3);
			for(var path : paths){
				var mesh = Geometry.generateThickLineMesh(path.toPoints());
				for(int i = 0; i<mesh.verts().size(); i++) assertTrue(mesh.verts().getPos(i).isFinite());
			}
			var arrow   = paths.get(paths.size() - 1).toPoints().points();
			var back    = new Vector2f(arrow.getFirst()).add(arrow.getLast()).mul(0.5F);
			var tangent = controls.getLast().sub(controls.get(2), new Vector2f());
			assertTrue(new Vector2f(arrow.get(1)).sub(back).dot(tangent)>0, "Arrow faces the destination");
		}
	}
	
	@Test
	public void pointerBendsFlipAtSceneEdges(){
		var top = GridPresentation.pointerControls(GRID, new GridScene.Pointer(5, 2, 1, Col.BLUE, "", 1));
		assertEquals(top.get(1).y, 50F);
		assertEquals(top.get(2).y, 50F);
		assertEquals(top.getFirst().y, 10F);
		assertEquals(top.getLast().y, 10F);
		var bottom = GridPresentation.pointerControls(GRID, new GridScene.Pointer(16*29 + 2, 16*29 + 5, 1, Col.BLUE, "", 1));
		assertEquals(bottom.get(1).y, 550F);
		assertEquals(bottom.get(2).y, 550F);
		// Only the handle that crosses the boundary flips.
		var mixed = GridPresentation.pointerControls(GRID, new GridScene.Pointer(18, 5, 1, Col.BLUE, "", 1));
		assertEquals(mixed.get(1).y, 70F);
		assertEquals(mixed.get(2).y, 50F);
		var middle = GridPresentation.pointerControls(GRID, new GridScene.Pointer(162, 165, 1, Col.BLUE, "", 1));
		assertEquals(middle.get(1).y, 250F);
		assertEquals(middle.get(2).y, 250F);
		var smallGrid = new GridUtils.ByteGridSize(16, 20, new Extent2D(320, 20));
		var small     = GridPresentation.pointerControls(smallGrid, new GridScene.Pointer(2, 5, 1, Col.BLUE, "", 1));
		for(var controls : List.of(top, bottom, mixed, middle, small)){
			float height = controls == small? 20 : 600;
			var   curve  = new BezierCurveRes(controls);
			for(int i = 0; i<=100; i++){
				float y = curve.eval(i/100F, null).y;
				assertTrue(y>=0 && y<=height, "Pointer curve stays inside the scene");
			}
		}
	}
	
	@Test
	public void labelsPreferShortValuesThenSeparateNameAndValue(){
		var target = new MultiRendererBuffer.TokenBuilder(FONT);
		GridPresentation.renderFieldLabel(target, new GridRect(0, 0, 160, 20), Col.BLUE, 20,
		                                  "Count", "a very long formatted value", "42");
		var strings = ((PrimitiveBuffer.TokenSet.Strings)target.tokens().iterator().next()).strings();
		assertEquals(strings.getFirst().string(), "Count: 42");
		target = new MultiRendererBuffer.TokenBuilder(FONT);
		GridPresentation.renderFieldLabel(target, new GridRect(0, 0, 160, 20), Col.BLUE, 20,
		                                  "A very long field name", "42", "42");
		strings = StreamSupport.stream(target.tokens().spliterator(), false)
		                       .filter(t -> t instanceof PrimitiveBuffer.TokenSet.Strings)
		                       .flatMap(t -> ((PrimitiveBuffer.TokenSet.Strings)t).strings().stream()).toList();
		assertEquals(strings.size(), 4, "Name and value each have an outline");
		assertEquals(strings.get(2).string(), "42");
		assertTrue(strings.getFirst().y()<strings.get(2).y());
	}
	
	@Test
	public void valuelessLabelsUseTheWholeArea(){
		var target = new MultiRendererBuffer.TokenBuilder(FONT);
		GridPresentation.renderFieldLabel(target, new GridRect(0, 0, 160, 20), Col.BLUE, 20, "next", null, null);
		var strings = ((PrimitiveBuffer.TokenSet.Strings)target.tokens().iterator().next()).strings();
		assertEquals(strings.getFirst().string(), "next");
		assertEquals(strings.getFirst().pixelHeight(), 20F);
	}
	
	@Test
	public void crampedLabelsSquashAndTruncateInsteadOfShrinking(){
		var target = new MultiRendererBuffer.TokenBuilder(FONT);
		GridPresentation.renderFieldLabel(target, new GridRect(0, 0, 30, 20), Col.BLUE, 20, "value:typeID", null, null);
		var draw = ((PrimitiveBuffer.TokenSet.Strings)target.tokens().iterator().next()).strings().getFirst();
		assertEquals(draw.pixelHeight(), 20F);
		assertEquals(draw.string(), "value", "Keeps every character that fits at half width");
		assertTrue(FONT.getStringBounds(draw.string(), 20).width()*draw.xScale()<=30);
	}
	
	@Test
	public void chunkFlagsAreDecodedAndHoverableAtSmallScales() throws Exception{
		var cluster = Cluster.emptyMem();
		var chunk   = AllocateTicket.bytes(300).submit(cluster);
		var info    = FieldReader.readFields(cluster, Chunk.PIPE, DataPos.from(chunk.getPtr()), null, "Chunk");
		var flags   = (BitMergerInspectRead.Value<?>)info.fields().getFirst().value();
		assertEquals(flags.values().size(), 2);
		assertEquals(flags.values().getFirst().val(), NumberSize.SHORT);
		assertEquals(flags.values().getFirst().offset(), 0);
		assertEquals(flags.values().getLast().offset(), 3);
		for(float scale : new float[]{2, 20}){
			var target = new MultiRendererBuffer.TokenBuilder(FONT);
			var frame  = new SessionSetView.FrameData(cluster.getSource(), IPC.RangeSet.EMPTY, "");
			var scene  = new GridScene(target, frame, new GridUtils.ByteGridSize(16, scale, new Extent2D(320, 600)));
			scene.build();
			var messages = scene.messages.collect(chunk.getPtr().getValue());
			assertTrue(messages.stream().anyMatch(m -> m.message().contains("bodyNumSize") && m.message().contains("SHORT")));
			assertTrue(messages.stream().anyMatch(m -> m.message().contains("nextSize")));
			assertTrue(StreamSupport.stream(target.tokens().spliterator(), false)
			                        .filter(t -> t instanceof PrimitiveBuffer.TokenSet.Lines)
			                        .map(t -> (PrimitiveBuffer.TokenSet.Lines)t)
			                        .flatMap(t -> t.paths().stream())
			                        .anyMatch(p -> p.toPoints().cyclic() && p.toPoints().color().equals(Col.WHITE)), "Magic header has a persistent outline");
		}
	}
	
	@Test
	public void freeExtentMetadataIsDistinctAndOrangeIsTranslucent() throws Exception{
		var cluster  = Cluster.emptyMem();
		var head     = AllocateTicket.bytes(64).submit(cluster);
		var tail     = AllocateTicket.bytes(64).submit(cluster);
		var freeTail = new FreeChunk(tail.getPtr(), tail.dataEnd() - tail.getPtr().getValue(), ChunkPointer.NULL);
		var freeHead = new FreeChunk(head.getPtr(), head.dataEnd() - head.getPtr().getValue(), tail.getPtr());
		freeTail.write(cluster);
		freeHead.write(cluster);
		var target = new MultiRendererBuffer.TokenBuilder(FONT);
		var scene  = new GridScene(target, new SessionSetView.FrameData(cluster.getSource(), IPC.RangeSet.EMPTY, ""), GRID);
		scene.build();
		for(var free : List.of(freeHead, freeTail)){
			long start = free.getPtr().getValue(), pointerStart = free.dataStart() - Long.BYTES;
			assertTrue(scene.messages.collect(start).stream().anyMatch(m -> m.message().startsWith("Free extent header:")));
			assertTrue(scene.messages.collect(pointerStart).stream().anyMatch(m -> m.message().startsWith("Next free chunk:")));
			var colors   = new HashMap<Long, Col>();
			int outlines = 0;
			for(var token : target.tokens()){
				if(token instanceof PrimitiveBuffer.TokenSet.ByteEvents events){
					for(var bytes : events.tokens())
						for(var range : bytes.ranges()){
							for(long address : new long[]{start, pointerStart, free.dataStart()}){
								if(range.from()<=address && address<range.to()) colors.put(address, range.color());
							}
						}
				}
				if(token instanceof PrimitiveBuffer.TokenSet.Lines lines){
					for(var path : lines.paths()) if(path.toPoints().cyclic() && path.toPoints().color().a() == 0.5F) outlines++;
				}
			}
			assertEquals(colors.size(), 3);
			assertEquals(colors.get(start).a(), 0.5F);
			assertEquals(colors.get(pointerStart).a(), 0.5F);
			assertEquals(colors.get(free.dataStart()).a(), 0.5F);
			assertNotEquals(colors.get(start), colors.get(pointerStart));
			assertNotEquals(colors.get(start), colors.get(free.dataStart()));
			assertTrue(outlines>=4, "Both free headers and both pointers, including the null pointer, have static outlines");
		}
	}
	
	@Test
	public void chunkHoverIncludesHeaderCapacityAndCachedContinuation() throws Exception{
		var cluster = Cluster.emptyMem();
		var tail    = AllocateTicket.bytes(64).submit(cluster);
		var head    = AllocateTicket.bytes(32).withNext(tail).submit(cluster);
		head.setSize(16);
		head.syncStruct();
		var frame = new SessionSetView.FrameData(cluster.getSource(), IPC.RangeSet.EMPTY, "");
		var scene = new GridScene(new MultiRendererBuffer.TokenBuilder(FONT), frame, GRID);
		scene.build();
		int staticCount = scene.buffer.tokenCount();
		assertTrue(scene.messages.collect(head.dataStart()).stream().anyMatch(m -> m.message().equals("Unreferenced chunk")));
		assertFalse(scene.messages.collect(head.dataStart()).stream().anyMatch(m -> m.message().equals("Used payload")));
		assertTrue(scene.messages.collect(head.dataStart() + 20).stream().anyMatch(m -> m.message().equals("Unused capacity")));
		for(long p = head.dataStart(); p<head.dataEnd(); p++){
			var     messages = scene.messages.collect(p);
			boolean used     = p<head.dataStart() + head.getSize();
			assertFalse(messages.stream().anyMatch(m -> m.message().equals("Used payload")));
			assertEquals(messages.stream().anyMatch(m -> m.message().equals("Unused capacity")), !used);
		}
		assertTrue(scene.byteLocation(head.dataStart() + 5).contains(head.getPtr() + "+5"));
		assertTrue(scene.byteLocation(head.getPtr().getValue()).contains("header + 0"));
		// Changing the live chain after building must not alter the displayed snapshot's cached overlay.
		head.setNextPtr(ChunkPointer.NULL);
		head.syncStruct();
		var target = new MultiRendererBuffer.TokenBuilder(FONT);
		scene.renderHover(target, head.dataStart(), 2);
		assertEquals(scene.buffer.tokenCount(), staticCount, "Hover only appends to the dynamic overlay buffer");
		int meshes = 0, outlines = 0;
		for(var token : target.tokens()){
			if(token instanceof PrimitiveBuffer.TokenSet.Meshes m) meshes += m.meshes().size();
			if(token instanceof PrimitiveBuffer.TokenSet.Lines l) outlines += l.paths().size();
		}
		assertEquals(meshes, 2, "Full capacity fills for the hovered chunk and continuation");
		assertTrue(outlines>=4, "Each chunk has header and full-capacity outlines");
		var outside = new MultiRendererBuffer.TokenBuilder(FONT);
		scene.renderHover(outside, frame.contents().getIOSize(), 2);
		assertEquals(outside.tokenCount(), 0);
	}
}
