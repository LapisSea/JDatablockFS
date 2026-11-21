package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.io.impl.MemoryData;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/**
 * Idle optimizer regression tests. Job preparation is sectioned into short lock holds
 * (pick, chain, sample, per-candidate chain, resolve); these tests pin that a full pass
 * still rewrites deep diff chains, keeps every frame reconstructable, and never wedges
 * concurrent reads.
 */
public class IdleOptimizerTest{
	
	private static FrameDB.IdlePolicy alwaysQuietIdle(int sliceMillis){
		return new FrameDB.IdlePolicy(0, 6, 64L*1024*1024, sliceMillis, 200, 10);
	}
	
	/** Stores a full frame plus {@code diffs} chained diffs, each flipping a few bytes. Returns per-frame content history. */
	private static List<byte[]> storeDeepChain(FrameDB db, String name, int diffs) throws Exception{
		List<byte[]> history = new ArrayList<>();
		var bytes = new byte[1024];
		history.add(bytes);
		db.store(name, new IPC.FullFrame(1, bytes, IPC.RangeSet.EMPTY, "frame 1"));
		for(int i = 2; i<=diffs + 1; i++){
			var next = bytes.clone();
			Arrays.fill(next, (i - 2)*40 % 900, (i - 2)*40 % 900 + 20, (byte)i);
			var diff = FrameUtils.computeDiff(bytes, next);
			db.store(name, new IPC.DiffFrame(i, i - 1, diff.newSize().orElse(-1), diff.blocks(), new IPC.RangeSet(new long[]{0, 1}), "frame " + i, i*10L));
			history.add(next);
			bytes = next;
		}
		return history;
	}
	
	@Test
	public void optimizerRewritesDeepChainAndPreservesEveryFrame() throws Exception{
		var db      = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(50, 1024*1024, 100, true));
		var history = storeDeepChain(db, "opt", 24);
		var idle    = alwaysQuietIdle(50);
		
		int depthBefore = FrameDependencies.layout(db.dependencies("opt")).maxDepth();
		assertTrue(depthBefore >= 20, "Expected a deep chain before optimization, got " + depthBefore);
		
		for(int i = 0; i<1000 && !db.optimizationStatus().state().equals("Idle pass complete"); i++)
			db.optimizeIdleSlice(idle);
		assertEquals(db.optimizationStatus().state(), "Idle pass complete");
		
		var depthAfter = FrameDependencies.layout(db.dependencies("opt")).maxDepth();
		assertTrue(db.optimizationStatus().rewritten() > 0, "Optimizer rewrote nothing");
		assertTrue(depthAfter < depthBefore, "Depth not reduced: " + depthBefore + " -> " + depthAfter);
		
		for(int i = 1; i<=history.size(); i++)
			assertEquals(db.resolveIndex("opt", i).data(), history.get(i - 1), "Frame " + i + " content changed");
	}
	
	@Test
	public void passResumesAfterNewFramesInsteadOfRescanning() throws Exception{
		var db      = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(50, 1024*1024, 100, true));
		var history = storeDeepChain(db, "resume", 24);
		var idle    = alwaysQuietIdle(50);
		runPass(db, idle);
		long inspected = db.optimizationStatus().inspected();
		
		var bytes = history.getLast();
		for(int uid = history.size() + 1, end = uid + 3; uid<end; uid++){
			var next = bytes.clone();
			Arrays.fill(next, uid, uid + 10, (byte)uid);
			var diff = FrameUtils.computeDiff(bytes, next);
			db.store("resume", new IPC.DiffFrame(uid, uid - 1, diff.newSize().orElse(-1), diff.blocks(), IPC.RangeSet.EMPTY, "frame " + uid, uid*10L));
			history.add(next);
			bytes = next;
		}
		runPass(db, idle);
		assertEquals(db.optimizationStatus().inspected() - inspected, 3, "Only the new frames should be inspected");
		
		for(int i = 1; i<=history.size(); i++)
			assertEquals(db.resolveIndex("resume", i).data(), history.get(i - 1), "Frame " + i + " content changed");
	}
	
	private static void runPass(FrameDB db, FrameDB.IdlePolicy idle) throws Exception{
		do db.optimizeIdleSlice(idle);
		while(!db.optimizationStatus().state().equals("Idle pass complete"));
	}
	
	@Test
	public void resolveIndexProceedsWhileOptimizerRuns() throws Exception{
		var db      = new FrameDB(MemoryData.empty(), new FrameDB.DiffPolicy(50, 1024*1024, 100, true));
		var history = storeDeepChain(db, "race", 30);
		db.startIdleOptimizer(alwaysQuietIdle(1));
		try{
			var random    = new Random(99);
			long maxNanos = 0;
			for(int i = 0; i<800; i++){
				int    frame  = 1 + random.nextInt(history.size());
				long start  = System.nanoTime();
				var    data = db.resolveIndex("race", frame).data();
				maxNanos    = Math.max(maxNanos, System.nanoTime() - start);
				assertEquals(data, history.get(frame - 1), "Frame " + frame + " content wrong under optimizer load");
			}
			assertTrue(maxNanos < 5_000_000_000L, "A single resolveIndex blocked for " + (maxNanos/1_000_000L) + " ms");
		}finally{
			db.close();
		}
	}
}
