package com.lapissea.dfs.run;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DefragmentManager;
import com.lapissea.dfs.io.IOHook;
import com.lapissea.dfs.io.IOInterface;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.collections.ContiguousIOList;
import com.lapissea.dfs.objects.collections.HashIOMap;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.IOType;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IONullability;
import com.lapissea.dfs.type.field.annotations.IOValue;
import org.testng.annotations.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.LongStream;

import static com.lapissea.dfs.core.DefragmentManager.FreeFoundAction.ERROR;
import static com.lapissea.dfs.type.field.annotations.IONullability.Mode.NULLABLE;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Replacing a value must release what only the old value owned and nothing the new value still uses
 */
public class HashIOMapReplaceTests{
	
	@IOValue
	public static class Owner extends IOInstance.Managed<Owner>{
		@IODependency.VirtualNumSize
		public ChunkPointer a = ChunkPointer.NULL;
		@IODependency.VirtualNumSize
		public ChunkPointer b = ChunkPointer.NULL;
		
		public Owner(){ }
		public Owner(ChunkPointer a, ChunkPointer b){
			this.a = a;
			this.b = b;
		}
		
		@Override
		public boolean equals(Object o){ return o instanceof Owner h && a.equals(h.a) && b.equals(h.b); }
		@Override
		public int hashCode(){ return Objects.hash(a, b); }
	}
	
	@IOValue
	public static class Box extends IOInstance.Managed<Box>{
		@IOValue.Generic
		@IONullability(NULLABLE)
		public Object child;
		
		public Box(){ }
		public Box(Object child){ this.child = child; }
	}
	
	private static ChunkPointer alloc(Cluster cluster, long val) throws IOException{
		return AllocateTicket.bytes(16).withDataPopulated((p, io) -> io.writeInt8(val)).submit(cluster).getPtr();
	}
	
	private static long read(Cluster cluster, ChunkPointer ptr) throws IOException{
		try(var io = ptr.dereference(cluster).io()){
			return io.readInt8();
		}
	}
	
	/**
	 * Not a root, so that the map is the only owner
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static ContiguousIOList<Owner> newList(Cluster cluster) throws IOException{
		var struct = Struct.Unmanaged.ofUnmanaged((Class)ContiguousIOList.class);
		return (ContiguousIOList<Owner>)struct.make(cluster, AllocateTicket.bytes(64).submit(cluster), IOType.of(ContiguousIOList.class, Owner.class));
	}

	private static IOMap<Object, Object> open(Cluster cluster) throws IOException{
		return cluster.roots().<IOMap<Object, Object>>builder(1).withType(IOType.of(HashIOMap.class, Object.class, Object.class)).request();
	}
	
	@Test
	public void replacingOwnerWithPlainValueReleasesChunk() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		map.put("k", new Owner(alloc(cluster, 1), ChunkPointer.NULL));
		
		map.put("k", "plain");
		
		assertThat(map.get("k")).isEqualTo("plain");
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void replacingOwnerWithOwnerReleasesOnlyTheOldChunk() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		map.put("k", new Owner(alloc(cluster, 1), ChunkPointer.NULL));
		var next = alloc(cluster, 2);
		
		map.put("k", new Owner(next, ChunkPointer.NULL));
		
		cluster.scanGarbage(ERROR);
		assertThat(read(cluster, ((Owner)map.get("k")).a)).isEqualTo(2);
	}
	
	@Test
	public void readModifyPutKeepsSharedChunk() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var ptr     = alloc(cluster, 7);
		map.put("k", new Owner(ptr, ChunkPointer.NULL));
		
		map.put("k", new Owner(ptr, ChunkPointer.NULL));
		map.put("k", map.get("k"));
		
		assertThat(read(cluster, ((Owner)map.get("k")).a)).isEqualTo(7);
		cluster.scanGarbage(ERROR);
		
		assertThat(map.remove("k")).isTrue();
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void partialOverlapReleasesOnlyTheDroppedChunk() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var kept    = alloc(cluster, 3);
		map.put("k", new Owner(kept, alloc(cluster, 4)));
		
		map.put("k", new Owner(ChunkPointer.NULL, kept));
		
		assertThat(read(cluster, ((Owner)map.get("k")).b)).isEqualTo(3);
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void wholeChainOfOwnedChunkIsReleased() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var tail    = AllocateTicket.bytes(16).submit(cluster);
		var head    = AllocateTicket.bytes(16).withNext(tail).submit(cluster);
		map.put("k", new Owner(head.getPtr(), ChunkPointer.NULL));
		cluster.scanGarbage(ERROR);
		
		map.put("k", "plain");
		
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void nestedOwnerIsReleased() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		map.put("k", new Box(new Box(new Owner(alloc(cluster, 5), ChunkPointer.NULL))));
		
		map.put("k", new Box("no pointers"));
		
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void ownerKeyIsReleasedWhenTheKeyObjectIsReplaced() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var key     = new Owner(alloc(cluster, 1), ChunkPointer.NULL);
		map.put(key, "a");
		
		map.put(key, "b");
		
		assertThat(read(cluster, key.a)).isEqualTo(1);
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void replacedUnmanagedValueIsReleasedWithItsContents() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var list    = newList(cluster);
		list.add(new Owner(alloc(cluster, 9), ChunkPointer.NULL));
		map.put("k", list);
		cluster.scanGarbage(ERROR);
		
		map.put("k", "plain");
		
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void sameUnmanagedValueSurvivesPuttingItBack() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var list    = newList(cluster);
		list.add(new Owner(alloc(cluster, 9), ChunkPointer.NULL));
		map.put("k", list);
		
		map.put("k", map.get("k"));
		
		@SuppressWarnings("unchecked")
		var loaded = (ContiguousIOList<Owner>)map.get("k");
		assertThat(loaded.size()).isEqualTo(1);
		assertThat(read(cluster, loaded.get(0).a)).isEqualTo(9);
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void replacingDuringIncrementalResizeReleasesChunks() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		for(int i = 0; i<300; i++){
			map.put(i, new Owner(alloc(cluster, i), ChunkPointer.NULL));
			for(int back = Math.max(0, i - 5); back<=i; back++){
				map.put(back, new Owner(alloc(cluster, back*10L), ChunkPointer.NULL));
				cluster.scanGarbage(ERROR);
			}
		}
		assertThat(read(cluster, ((Owner)map.get(100)).a)).isEqualTo(1000);
	}
	
	@Test
	public void rolledBackReplaceKeepsTheOldChunk() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var ptr     = alloc(cluster, 11);
		map.put("k", new Owner(ptr, ChunkPointer.NULL));
		
		try(var ignored = cluster.getSource().startTransaction()){
			map.put("k", "plain");
		}
		
		assertThat(read(cluster, ((Owner)map.get("k")).a)).isEqualTo(11);
		cluster.scanGarbage(ERROR);
	}
	
	private static final class WriteLog implements IOHook{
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
	
	/**
	 * Every write boundary must hold the old value with its chunk intact, or the new value
	 */
	@Test
	public void replaceIsCrashConsistent() throws IOException{
		var log     = new WriteLog();
		var cluster = Cluster.init(MemoryData.builder().withOnWrite(log).build());
		var map     = open(cluster);
		
		for(int i = 0; i<40; i++){
			map.put("k" + i, new Owner(alloc(cluster, 100 + i), ChunkPointer.NULL));
		}
		for(int i = 0; i<40; i++){
			var key    = "k" + i;
			var oldVal = (Owner)map.get(key);
			var expect = 100L + i;
			var next   = i%2 == 0? "plain" : (Object)new Owner(alloc(cluster, 500 + i), ChunkPointer.NULL);
			
			log.snapshots.clear();
			log.armed = true;
			map.put(key, next);
			log.armed = false;
			
			assertThat(log.snapshots).isNotEmpty();
			for(var snapshot : log.snapshots){
				var crashed = new Cluster(MemoryData.of(snapshot));
				var found   = open(crashed).get(key);
				if(found instanceof Owner owner && owner.equals(oldVal)){
					assertThat(read(crashed, owner.a)).as("old chunk of %s", key).isEqualTo(expect);
				}else{
					assertThat(found).isEqualTo(next);
				}
				// An owner allocated for the new value is unreachable until the put, so only plain values can demand no garbage
				crashed.scanGarbage(i%2 == 0? ERROR : DefragmentManager.FreeFoundAction.NOTHING);
			}
		}
	}
}
