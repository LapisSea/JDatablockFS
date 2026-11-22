package com.lapissea.dfs.inspect.display.renderers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

public final class ByteGridChunks{
	public static final int WINDOW_SIZE = 1<<16;
	
	public record Chunk(int byteOffset, List<PrimitiveBuffer.ByteToken> tokens){ }
	
	private ByteGridChunks(){ }
	
	public static List<Chunk> split(List<PrimitiveBuffer.ByteToken> tokens){
		Map<Integer, List<PrimitiveBuffer.ByteToken>> chunks = new LinkedHashMap<>();
		
		for(var token : tokens){
			Map<Integer, LocalToken> local = new LinkedHashMap<>();
			
			for(var range : token.ranges()){
				forWindows(range.from(), range.to(), (base, end) -> {
					var part = local.computeIfAbsent(base, ignored -> new LocalToken());
					part.ranges.add(new ByteGridRender.DrawRange(Math.max(range.from(), base) - base, end - base, range.color()));
				});
			}
			
			for(var event : token.ioEvents()){
				forWindows(event.from(), event.to(), (base, end) -> {
					var part = local.computeIfAbsent(base, ignored -> new LocalToken());
					part.events.add(new ByteGridRender.IOEvent(Math.max(event.from(), base) - base, end - base, event.type()));
				});
			}
			
			for(var entry : local.entrySet()){
				int base = entry.getKey();
				var part = entry.getValue();
				
				chunks.computeIfAbsent(base, ignored -> new ArrayList<>()).add(new PrimitiveBuffer.ByteToken(
					token.dataOffset() - base, token.data(), part.ranges, part.events
				));
			}
		}
		
		List<Chunk> result = new ArrayList<>(chunks.size());
		chunks.forEach((base, parts) -> result.add(new Chunk(base, parts)));
		
		return result;
	}
	
	private static void forWindows(int from, int to, BiConsumer<Integer, Integer> action){
		if(from == to) return;
		
		for(long base = (long)(from/WINDOW_SIZE)*WINDOW_SIZE; base<to; base += WINDOW_SIZE){
			action.accept((int)base, (int)Math.min(to, base + WINDOW_SIZE));
		}
	}
	
	private static final class LocalToken{
		final List<ByteGridRender.DrawRange> ranges = new ArrayList<>();
		final List<ByteGridRender.IOEvent>   events = new ArrayList<>();
	}
}
