package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.display.imgui.components.FrameDependenciesComponent;
import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.io.impl.MemoryData;
import imgui.ImGui;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class FrameDependenciesTest{
	/// A source belongs to one database for its whole life, so reopening reads the same bytes from new storage, like a file.
	static FrameDB reopen(FrameDB db, MemoryData storage) throws Exception{
		var bytes = storage.readAll();
		db.close();
		return new FrameDB(MemoryData.of(bytes));
	}
	
	@Test
	public void storedDependenciesReflectSquashingAndSurviveReopen() throws Exception{
		var storage = MemoryData.empty();
		var db      = new FrameDB(storage);
		db.store("tree", new IPC.FullFrame(1, new byte[1024], IPC.RangeSet.EMPTY, ""));
		for(int i = 2; i<=70; i++)
			db.store("tree", new IPC.DiffFrame(i, i - 1, -1, new FrameUtils.DiffBlock[]{new FrameUtils.DiffBlock(0, new byte[]{(byte)i})}, IPC.RangeSet.EMPTY, ""));
		var frames = reopen(db, storage).dependencies("tree");
		assertEquals(frames.size(), 70);
		assertTrue(frames.getFirst().full());
		assertEquals(frames.getFirst().storedBytes(), 1024L);
		assertTrue(frames.stream().anyMatch(f -> !f.full() && f.previousUid()<f.uid() - 1), "Expose stored squashed edges rather than synthesizing a linear history");
		assertEquals(frames.getLast().parts(), 1);
		assertEquals(frames.getLast().storedBytes(), 1L);
		var layout = FrameDependencies.layout(frames);
		assertEquals(layout.fullCount(), 1);
		assertEquals(layout.diffCount(), 69);
		assertTrue(layout.maxDepth()<69);
		db.clear("tree");
		assertTrue(db.dependencies("tree").isEmpty());
	}
	@Test
	public void branchingMissingBasesAndCyclesRemainInspectable(){
		var layout = FrameDependencies.layout(List.of(
			new FrameDependencies.Frame(1, 10, null, 100, 0, -1),
			new FrameDependencies.Frame(2, 20, 10L, 3, 1, -1),
			new FrameDependencies.Frame(3, 30, 10L, 4, 2, 200),
			new FrameDependencies.Frame(4, 40, 999L, 0, 0, 0),
			new FrameDependencies.Frame(5, 50, 60L, 1, 1, -1),
			new FrameDependencies.Frame(6, 60, 50L, 1, 1, -1)));
		assertEquals(layout.rows().size(), 6);
		assertEquals(layout.rows().get(1).depth(), 1);
		assertEquals(layout.rows().get(2).depth(), 1);
		assertTrue(layout.rows().stream().anyMatch(r -> r.problem().startsWith("Missing base")));
		assertTrue(layout.rows().stream().anyMatch(r -> r.problem().startsWith("Cycle")));
	}
	@Test
	public void nativeTreeRendersAndDoesNotScanWhileHidden() throws Exception{
		var reads = new AtomicInteger();
		var session = new SessionSetView.SessionView(){
			public String name()                                { return "tree"; }
			public int frameCount()                             { return 3; }
			public SessionSetView.FrameData getFrameData(int id){ throw new AssertionError("Must not reconstruct snapshots"); }
			public Optional<List<FrameDependencies.Frame>> dependencies(){
				reads.incrementAndGet();
				return Optional.of(List.of(
					new FrameDependencies.Frame(1, 1, null, 10, 0, -1),
					new FrameDependencies.Frame(2, 2, 1L, 1, 1, -1),
					new FrameDependencies.Frame(3, 3, 1L, 2, 1, -1)));
			}
		};
		var context = ImGui.createContext();
		ImGui.setCurrentContext(context);
		try{
			var io = ImGui.getIO();
			io.setIniFilename(null);
			io.setDisplaySize(1200, 800);
			io.setDeltaTime(1F/60);
			io.getFonts().addFontDefault();
			io.getFonts().getTexDataAsRGBA32(new ImInt(), new ImInt());
			io.getFonts().setTexID(1);
			var open      = new ImBoolean(false);
			var component = new FrameDependenciesComponent(open, () -> Optional.of(session), () -> 2, ignored -> { });
			ImGui.newFrame();
			component.imRender(null, null);
			ImGui.render();
			assertEquals(reads.get(), 0);
			open.set(true);
			for(int i = 0; i<10; i++){
				ImGui.newFrame();
				component.imRender(null, null);
				ImGui.render();
				Thread.sleep(10);
			}
			assertEquals(reads.get(), 1);
			assertTrue(ImGui.getDrawData().getTotalVtxCount()>0);
			open.set(false);
			ImGui.newFrame();
			component.imRender(null, null);
			ImGui.render();
			assertEquals(ImGui.getDrawData().getTotalVtxCount(), 0);
			assertEquals(reads.get(), 1);
		}finally{ ImGui.destroyContext(context); }
	}
}
