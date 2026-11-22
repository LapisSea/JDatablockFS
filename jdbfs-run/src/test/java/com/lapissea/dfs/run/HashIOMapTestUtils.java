package com.lapissea.dfs.run;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.io.IOHook;
import com.lapissea.dfs.io.IOInterface;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.collections.HashIOMap;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.type.IOType;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

final class HashIOMapTestUtils{
	
	private HashIOMapTestUtils(){ }
	
	/// Records the source after every write event while armed.
	static final class WriteLog implements IOHook{
		boolean armed;
		final List<byte[]> snapshots = new ArrayList<>();
		
		@Override
		public void writeEvent(IOInterface data, LongStream changeIds) throws IOException{
			if(!armed) return;
			var snapshot = data.readAll();
			// A commit applies its writes then its shrink as separate events, the WAL makes them one crash point
			if(!snapshots.isEmpty() && snapshot.length<snapshots.getLast().length) snapshots.removeLast();
			snapshots.add(snapshot);
		}
	}
	
	static IOMap<Object, Object> open(Cluster cluster) throws IOException{
		return cluster.roots().<IOMap<Object, Object>>builder(1).withType(IOType.of(HashIOMap.class, Object.class, Object.class)).request();
	}
	
	/// Allocates a 16 byte chunk holding the value.
	static ChunkPointer alloc(Cluster cluster, long val) throws IOException{
		return AllocateTicket.bytes(16).withDataPopulated((p, io) -> io.writeInt8(val)).submit(cluster).getPtr();
	}
}
