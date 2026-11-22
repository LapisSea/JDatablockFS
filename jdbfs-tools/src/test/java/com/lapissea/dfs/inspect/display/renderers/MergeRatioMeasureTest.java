package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.dfs.utils.RawRandom;
import org.testng.annotations.Test;

/**
 * Large scene build time measure: replicates LogServerDummyData.mapAdd (a hashmap of random
 * strings) locally without any connection and times scene build and merge solve.
 * Run with -Dentries=500 for the big map.
 */
public class MergeRatioMeasureTest{
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c)                               { return true; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};
	
	@Test
	public void measureLargeMap() throws Exception{
		int                entries = Integer.getInteger("entries", 500);
		var                cluster = Cluster.init(MemoryData.empty());
		IOMap<Integer, String> map = cluster.roots().request(0, IOMap.class, Integer.class, String.class);
		for(int i = 0; i<entries; i++){
			var val = ("int(" + map.size() + ")").repeat(new RawRandom(cluster.getSource().getIOSize() + map.size()).nextInt(20));
			map.put((int)map.size(), val);
		}
		System.out.println("DATA SIZE: " + cluster.getSource().getIOSize() + ", entries: " + map.size());
		
		// GridScene opens its own providers over the frame contents, so hand it an unclaimed view
		// instead of the cluster's source (which is owned by the cluster and would be rejected).
		var frame = new SessionSetView.FrameData(MemoryData.viewOf(cluster.getSource().readAll()), IPC.RangeSet.EMPTY, "");
		var grid  = new GridUtils.ByteGridSize(16, 20, new Extent2D(320, 600));
		for(int round = 0; round<5; round++){
			long   start  = System.nanoTime();
			var    buffer = new MergingPrimitiveBuffer(FONT, grid, true);
			var    scene  = new GridScene(buffer, frame, grid);
			scene.build();
			long   built   = System.nanoTime();
			buffer.tokens(); // triggers the solve
			long   solvedT = System.nanoTime();
			System.out.println("TOTAL SETS: " + buffer.tokenCount() + ", round " + round + ": build " + (built-start)/1_000_000 + "ms, solve " + (solvedT-built)/1_000_000 + "ms");
		}
	}
}
