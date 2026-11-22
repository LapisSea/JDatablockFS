package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.inspect.ByteGridStress;
import com.lapissea.dfs.inspect.display.grid.GridScene;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.iterableplus.Match;

/**
 * Times the static grid scene build of a large map, without a GPU. Arguments: entry count (default 2000), iterations (default 8).
 */
public final class GridSceneBuildBench{
	private GridSceneBuildBench(){ }

	/// The real MSDF metrics, so strings are laid out and squashed like in the app.
	private static PrimitiveBuffer.FontRednerer realFont(){
		var table = Glyphs.loadTable("/font/CourierPrime/Regular/atlas.json");
		return new PrimitiveBuffer.FontRednerer(){
			@Override
			public boolean canDisplay(char c){
				var i = table.index.getOrDefault(c, -1);
				return i != -1 && !table.empty.get(i);
			}
			@Override
			public DrawFont.Bounds getStringBounds(String string, float fontScale){
				float width = 0;
				for(int i = 0; i<string.length(); i++){
					width += table.advance[table.index.getOrDefault(string.charAt(i), table.missingCharId)];
				}
				return new DrawFont.Bounds(width*table.fsScale*fontScale, fontScale);
			}
		};
	}

	public static void main(String[] args) throws Exception{
		int entries    = args.length>0? Integer.parseInt(args[0]) : 2000;
		int iterations = args.length>1? Integer.parseInt(args[1]) : 8;

		var frame = ByteGridStress.createMapFrame(entries);
		var font  = realFont();
		var grid  = GridUtils.ByteGridSize.compute(new Extent2D(1600, 1000), frame.contents().getIOSize(), Match.empty());
		System.out.printf("%d entries, %d bytes, %d bytes per row%n", entries, frame.contents().getIOSize(), grid.bytesPerRow());

		for(boolean merge : new boolean[]{true, false}){
			for(int i = 0; i<iterations; i++){
				long t0    = System.nanoTime();
				var  buff  = new MergingPrimitiveBuffer(font, grid, merge);
				var  scene = new GridScene(buff, frame, grid);
				scene.build();
				long t1 = System.nanoTime();
				buff.finalizeBuffer();
				long t2 = System.nanoTime();
				System.out.printf("merge=%-5s build %7.1f ms  finalize %7.1f ms  total %7.1f ms%n", merge, (t1 - t0)/1e6, (t2 - t1)/1e6, (t2 - t0)/1e6);
			}
		}
	}
}
