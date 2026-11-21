package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.io.impl.MemoryData;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.LongStream;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class DiffPolicyTest{
	private static void append(FrameDB db, String name, long uid, byte[] previous, byte[] current) throws Exception{
		var diff = FrameUtils.computeDiff(previous, current);
		db.store(name, new IPC.DiffFrame(uid, uid - 1, diff.newSize().orElse(-1), diff.blocks(), new IPC.RangeSet(new long[]{0, 1}), "frame " + uid, uid*10));
	}
	@Test
	public void encodingCostAndNearbyRangeCoalescing(){
		var base = new byte[128];
		var next = base.clone();
		next[0] = 1;
		next[4] = 1;
		var diff = FrameUtils.computeDiff(base, next);
		assertEquals(diff.blocks().length, 1);
		assertEquals(diff.blocks()[0].data().length, 5);
		assertEquals(FrameUtils.applyDiff(base, diff.blocks(), -1), next);
		assertTrue(FrameUtils.preferDiff(diff.blocks(), next.length));
		assertFalse(FrameUtils.preferDiff(new FrameUtils.DiffBlock[]{new FrameUtils.DiffBlock(0, next)}, next.length));
		assertFalse(FrameUtils.preferDiff(new FrameUtils.DiffBlock[0], 12), "Ties select full");
	}
	@Test
	public void depthRebasesIncomingFramesWithoutRewritingHistory() throws Exception{
		var db    = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(2, 1024, 100, true));
		var bytes = new byte[1024];
		db.store("depth", new IPC.FullFrame(1, bytes, IPC.RangeSet.EMPTY, ""));
		for(int i = 2; i<=4; i++){
			var next = bytes.clone();
			next[0] = (byte)i;
			append(db, "depth", i, bytes, next);
			bytes = next;
		}
		var frames = db.dependencies("depth");
		assertEquals(frames.get(2).previousUid(), Long.valueOf(2));
		assertEquals(frames.get(3).previousUid(), Long.valueOf(1));
		assertEquals(FrameDependencies.layout(frames).maxDepth(), 2);
		assertEquals(db.resolve("depth", 4).data(), bytes);
		var cost = db.measureReconstruction("depth", 4);
		assertEquals(cost.uid(), 4L);
		assertEquals(cost.bytes(), 1024);
		assertTrue(cost.nanos()>0);
		var row = FrameDependencies.layout(frames).rows().stream().filter(r -> r.frame().uid() == 4).findFirst().orElseThrow();
		assertEquals(row.patchBytes(), 1L);
		assertEquals(row.patchParts(), 1L);
		assertEquals(row.readBytes(), 1025L);
	}
	@Test
	public void byteAndPartBudgetsCreateFullCheckpoints() throws Exception{
		for(boolean partBudget : new boolean[]{false, true}){
			var db    = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(50, partBudget? 1024 : 64, partBudget? 2 : 100, true));
			var bytes = new byte[1024];
			db.store("budget", new IPC.FullFrame(1, bytes, IPC.RangeSet.EMPTY, ""));
			int writes = partBudget? 3 : 2;
			for(int i = 0; i<writes; i++){
				var next = bytes.clone();
				if(partBudget) next[i*100] = 1;
				else Arrays.fill(next, i*100, i*100 + 40, (byte)1);
				append(db, "budget", i + 2, bytes, next);
				bytes = next;
			}
			assertTrue(db.dependencies("budget").getLast().full());
			assertEquals(db.resolve("budget", writes + 1).data(), bytes);
		}
	}
	@Test
	public void localLoggingUsesSparseDiffsAndResetsItsBaseline() throws Exception{
		try(var local = new LocalLogConnection(false)){
			var session = local.openSession("local-diffs");
			var bytes   = new byte[1024];
			session.logSnapshot(DBLogConnection.Snapshot.capture(MemoryData.viewOf(bytes), LongStream.empty()));
			bytes[500] = 7;
			session.logSnapshot(DBLogConnection.Snapshot.capture(MemoryData.viewOf(bytes), LongStream.empty()));
			assertFalse(local.view.getAnySession().orElseThrow().dependencies().orElseThrow().getLast().full());
			assertEquals(session.readFrame(2), bytes);
			session.clear();
			session.logSnapshot(DBLogConnection.Snapshot.capture(MemoryData.viewOf(bytes), LongStream.empty()));
			assertTrue(local.view.getAnySession().orElseThrow().dependencies().orElseThrow().getFirst().full());
		}
	}
	@Test
	public void rebasingPreservesRandomizedHistoryThroughShrinkAndRegrowth() throws Exception{
		var db      = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(3, 64, 4, true));
		var random  = new Random(4711);
		var history = new ArrayList<byte[]>();
		var bytes   = new byte[256];
		history.add(bytes);
		db.store("resize", new IPC.FullFrame(1, bytes, IPC.RangeSet.EMPTY, ""));
		for(int i = 2; i<=100; i++){
			var next = Arrays.copyOf(bytes, i%7 == 0? random.nextInt(512) : bytes.length);
			for(int j = 0; j<8 && next.length>0; j++) next[random.nextInt(next.length)] = (byte)random.nextInt();
			append(db, "resize", i, bytes, next);
			bytes = next;
			history.add(bytes);
		}
		for(int i = 1; i<=100; i++){
			var frame = db.resolve("resize", i);
			assertEquals(frame.data(), history.get(i - 1), "Frame " + i);
			if(i>1){
				assertEquals(frame.stacktrace(), "frame " + i);
				assertEquals(frame.writeIntervalNanos(), i*10L);
				assertEquals(frame.writes().startsSizes(), new long[]{0, 1});
			}
		}
		assertTrue(FrameDependencies.layout(db.dependencies("resize")).maxDepth()<=3);
	}
}
