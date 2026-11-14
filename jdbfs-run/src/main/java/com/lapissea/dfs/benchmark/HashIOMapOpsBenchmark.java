package com.lapissea.dfs.benchmark;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.collections.HashIOMap;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IOValue;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.util.Random;
import java.util.concurrent.TimeUnit;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
@State(Scope.Thread)
public class HashIOMapOpsBenchmark{
	
	private static final int BATCH = 256;
	
	@IOValue
	public static class Owner extends IOInstance.Managed<Owner>{
		@IODependency.VirtualNumSize
		public ChunkPointer ptr = ChunkPointer.NULL;
		public Owner(){ }
		public Owner(ChunkPointer ptr){ this.ptr = ptr; }
	}
	
	@Param({"int", "mixed"})
	public String values;
	
	@Param({"5000"})
	public int size;
	
	private int[]                  present, absent;
	private int                    pos;
	private Cluster                cluster;
	private IOMap<Integer, Object> map;
	
	private IOMap<Integer, Object> newMap(Cluster cluster) throws IOException{
		return cluster.roots().request(1, HashIOMap.class, Integer.class, Object.class);
	}
	
	private Object value(Cluster cluster, int key) throws IOException{
		if(values.equals("int")) return key;
		return switch(key%3){
			case 0 -> key;
			case 1 -> "value-" + key;
			default -> new Owner(AllocateTicket.bytes(16).withDataPopulated((p, io) -> io.writeInt8(key)).submit(cluster).getPtr());
		};
	}
	
	private static void shuffle(int[] arr, Random rand){
		for(int i = arr.length - 1; i>0; i--){
			int j = rand.nextInt(i + 1), t = arr[i];
			arr[i] = arr[j];
			arr[j] = t;
		}
	}
	
	@Setup(Level.Trial)
	public void setup() throws IOException{
		var rand = new Random(1234);
		present = new int[size];
		absent = new int[size];
		for(int i = 0; i<size; i++){
			present[i] = i*2;
			absent[i] = i*2 + 1;
		}
		shuffle(present, rand);
		shuffle(absent, rand);
		
		cluster = Cluster.emptyMem();
		map = newMap(cluster);
		for(var k : present) map.put(k, value(cluster, k));
	}
	
	private int next(){
		pos = (pos + 1)&Integer.MAX_VALUE;
		return pos%size;
	}
	
	@Benchmark
	@OperationsPerInvocation(BATCH)
	public int getHit() throws IOException{
		int found = 0;
		for(int i = 0; i<BATCH; i++) if(map.get(present[next()]) != null) found++;
		return found;
	}
	
	@Benchmark
	@OperationsPerInvocation(BATCH)
	public int getMiss() throws IOException{
		int found = 0;
		for(int i = 0; i<BATCH; i++) if(map.get(absent[next()]) != null) found++;
		return found;
	}
	
	@Benchmark
	@OperationsPerInvocation(BATCH)
	public int removePutChurn() throws IOException{
		int changed = 0;
		for(int i = 0; i<BATCH; i++){
			var key = present[next()];
			if(map.remove(key)) changed++;
			map.put(key, value(cluster, key));
		}
		return changed;
	}
	
	@Benchmark
	@OperationsPerInvocation(2000)
	public long fillFresh() throws IOException{
		var freshCluster = Cluster.emptyMem();
		var fresh        = newMap(freshCluster);
		for(int i = 0; i<2000; i++){
			var k = present[i%size];
			fresh.put(k, value(freshCluster, k));
		}
		return fresh.size();
	}
}
