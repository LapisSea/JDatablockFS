package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.io.impl.MemoryData;
import org.testng.annotations.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

public class FrameIngestTest{
	
	/// A failed batch rolls back every frame in it, none may still be found as the base of a later diff.
	@Test
	public void rolledBackBatchLeavesNoDiffBase() throws Exception{
		// Verifying squashes walks each chain, which caches the frames of the batch.
		var db   = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(10, 1024*1024, 100, true));
		var diff = new FrameUtils.DiffBlock[]{new FrameUtils.DiffBlock(0, new byte[]{9})};
		db.store("rollback", new IPC.FullFrame(1, new byte[64], IPC.RangeSet.EMPTY, ""));
		expectThrows(IOException.class, () -> db.storeAll("rollback", List.of(
			new IPC.DiffFrame(2, 1, -1, diff, IPC.RangeSet.EMPTY, ""),
			new IPC.DiffFrame(3, 2, -1, diff, IPC.RangeSet.EMPTY, ""),
			new IPC.DiffFrame(4, 99, -1, diff, IPC.RangeSet.EMPTY, "")
		)));
		for(long base : new long[]{2, 3}){
			var e = expectThrows(IOException.class, () -> db.store("rollback", new IPC.DiffFrame(5, base, -1, diff, IPC.RangeSet.EMPTY, "")));
			assertTrue(e.getMessage().contains("Missing diff base"), e.getMessage());
		}
		assertEquals(db.store("rollback", new IPC.DiffFrame(2, 1, -1, diff, IPC.RangeSet.EMPTY, "")), 2L);
	}
	
	/**
	 * A database that keeps growing from a tiny first frame, like a new session. Rebasing a deep chain onto that first
	 * frame stored almost the whole frame as a diff every time, forever.
	 */
	@Test
	public void deepChainRebaseOntoAnOldBaseStoresAFullFrame() throws Exception{
		var db      = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(10, 1024*1024, 100, true));
		var history = new ArrayList<byte[]>();
		// Shares its first bytes with every later frame, so a rebased diff is a bit smaller than the frame itself.
		var bytes   = new byte[512];
		history.add(bytes);
		db.store("grow", new IPC.FullFrame(1, bytes, IPC.RangeSet.EMPTY, "frame 1"));
		for(int uid = 2; uid<=60; uid++){
			var next = Arrays.copyOf(bytes, bytes.length + 256);
			Arrays.fill(next, bytes.length, next.length, (byte)uid);
			var diff = FrameUtils.computeDiff(bytes, next);
			db.store("grow", new IPC.DiffFrame(uid, uid - 1, diff.newSize().orElse(-1), diff.blocks(), IPC.RangeSet.EMPTY, "frame " + uid, 1));
			history.add(next);
			bytes = next;
		}
		
		var frames = db.dependencies("grow");
		long full = frames.stream().filter(f -> f.previousUid() == null).count();
		assertTrue(full>1, "Expected a new full frame when the chain was rebased");
		for(var frame : frames){
			if(frame.previousUid() == null) continue;
			int size = history.get(frame.index() - 1).length;
			assertTrue(frame.storedBytes()*2<=size, "Frame " + frame.index() + " stored a diff of " + frame.storedBytes() + " B for a " + size + " B frame");
		}
		for(int i = 1; i<=history.size(); i++){
			assertEquals(db.resolveIndex("grow", i).data(), history.get(i - 1), "Frame " + i + " content changed");
		}
	}
}
