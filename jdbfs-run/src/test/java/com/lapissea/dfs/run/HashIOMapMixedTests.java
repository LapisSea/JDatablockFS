package com.lapissea.dfs.run;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DefragmentManager;
import com.lapissea.dfs.io.IOHook;
import com.lapissea.dfs.io.IOInterface;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.collections.HashIOMap;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.IOType;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.fuzz.FuzzingRunner;
import com.lapissea.fuzz.FuzzingStateEnv;
import com.lapissea.fuzz.Plan;
import com.lapissea.fuzz.RNGEnum;
import com.lapissea.fuzz.RunMark;
import com.lapissea.fuzz.distributed.master.DistributedSession;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.io.Serial;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.random.RandomGenerator;
import java.util.stream.LongStream;

import static com.lapissea.dfs.core.DefragmentManager.FreeFoundAction.ERROR;
import static com.lapissea.dfs.run.FuzzingUtils.stableRunAndSave;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every entry of a {@link HashIOMap} may hold a different type, including ones that own other chunks
 */
public class HashIOMapMixedTests{

	@BeforeClass(alwaysRun = true)
	public void preloadFuzzHelpers(){
		DistributedSession.preload();
	}

	@IOValue
	public static class Flat extends IOInstance.Managed<Flat>{
		public int  a;
		public long b;

		public Flat(){ }
		public Flat(int i){
			a = i;
			b = i*7L;
		}

		@Override
		public boolean equals(Object o){ return o instanceof Flat f && a == f.a && b == f.b; }
		@Override
		public int hashCode(){ return a; }
	}

	/**
	 * Owns another chunk, so only the walker can release everything it holds
	 */
	@IOValue
	public static class Owner extends IOInstance.Managed<Owner>{
		public int tag;
		
		@IODependency.VirtualNumSize
		public ChunkPointer ptr = ChunkPointer.NULL;
		
		public Owner(){ }
		public Owner(int tag, ChunkPointer ptr){
			this.tag = tag;
			this.ptr = ptr;
		}
		
		@Override
		public boolean equals(Object o){ return o instanceof Owner h && tag == h.tag; }
		@Override
		public int hashCode(){ return tag; }
	}
	
	/**
	 * Equal by id alone so that the key object a map returns can be told apart from the one it was asked with
	 */
	@IOValue
	public static class TaggedKey extends IOInstance.Managed<TaggedKey>{
		public int    id;
		public String tag;

		public TaggedKey(){ }
		public TaggedKey(int id, String tag){
			this.id = id;
			this.tag = tag;
		}

		@Override
		public boolean equals(Object o){ return o instanceof TaggedKey k && id == k.id; }
		@Override
		public int hashCode(){ return id; }
	}

	private static Object key(int i){
		return switch(i%3){
			case 0 -> i;
			case 1 -> "key" + i;
			default -> new Flat(i);
		};
	}

	private static ChunkPointer alloc(Cluster cluster, int i) throws IOException{
		return AllocateTicket.bytes(16).withDataPopulated((p, io) -> io.writeInt8(i)).submit(cluster).getPtr();
	}

	private static Object value(Cluster cluster, int i) throws IOException{
		return switch(Math.floorMod(i, 7)){
			case 0 -> i;
			case 1 -> (long)i*100_000L;
			case 2 -> "value-".repeat(i%50 == 2? 60 : i%6) + i;
			case 3 -> null;
			case 4 -> new Flat(i);
			case 5 -> new Owner(i, alloc(cluster, i));
			default -> new int[]{i, i + 1, i + 2};
		};
	}

	private static IOMap<Object, Object> open(Cluster cluster) throws IOException{
		return cluster.roots().<IOMap<Object, Object>>builder(1).withType(IOType.of(HashIOMap.class, Object.class, Object.class)).request();
	}

	private static Map<Object, Object> contents(IOMap<Object, Object> map) throws IOException{
		var result = new HashMap<Object, Object>();
		var iter   = map.iterator();
		while(iter.hasNext()){
			var e = iter.ioNext();
			if(result.containsKey(e.getKey())) throw new AssertionError("Duplicate key: " + e.getKey());
			result.put(e.getKey(), e.getValue());
		}
		return result;
	}

	private static boolean same(Map<Object, Object> a, Map<Object, Object> b){
		if(a.size() != b.size()) return false;
		for(var e : a.entrySet()){
			if(!b.containsKey(e.getKey()) || !Objects.deepEquals(e.getValue(), b.get(e.getKey()))) return false;
		}
		return true;
	}

	private static void assertMatches(IOMap<Object, Object> map, Map<Object, Object> model) throws IOException{
		assertThat(map.size()).isEqualTo(model.size());
		var found = contents(map);
		assertThat(same(found, model)).as("Contents differ\nfound:    %s\nexpected: %s", found, model).isTrue();
	}

	@Test
	public void removingEveryKindLeavesNoGarbage() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var model   = new HashMap<Object, Object>();

		for(int i = 0; i<140; i++){
			var val = value(cluster, i);
			map.put(key(i), val);
			model.put(key(i), val);
		}
		assertMatches(map, model);
		cluster.scanGarbage(ERROR);

		for(int i = 0; i<140; i += 2){
			assertThat(map.remove(key(i))).isTrue();
			model.remove(key(i));
			cluster.scanGarbage(ERROR);
		}
		assertMatches(map, model);
	}

	@Test
	public void replacingKeepsOtherEntriesInBucket() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var model   = new HashMap<Object, Object>();
		for(int i = 0; i<400; i++) map.put(i, i%2 == 0? i : "first" + i);
		for(int i = 0; i<400; i++){
			var val = i%3 == 0? (Object)(long)i : "second" + i;
			map.put(i, val);
			model.put(i, val);
		}
		assertMatches(map, model);
		cluster.scanGarbage(ERROR);
	}

	@Test
	public void getEntryReturnsTheStoredKeyOfLargeEntry() throws IOException{
		var map   = open(Cluster.emptyMem());
		var large = "x".repeat(2000);
		map.put(new TaggedKey(1, "stored"), large);
		
		var entry = map.getEntry(new TaggedKey(1, "asked"));
		
		assertThat(((TaggedKey)entry.getKey()).tag).isEqualTo("stored");
		assertThat(entry.getValue()).isEqualTo(large);
	}
	
	@Test
	public void largeValuesReleaseOnRemove() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		for(int i = 0; i<60; i++) map.put(i, "y".repeat(500) + i);
		
		for(int i = 0; i<60; i++){
			assertThat(map.get(i)).isEqualTo("y".repeat(500) + i);
			assertThat(map.remove(i)).isTrue();
		}
		
		assertThat(map.size()).isZero();
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void pointerKeyIsReleasedOnRemove() throws IOException{
		var cluster = Cluster.emptyMem();
		var map     = open(cluster);
		var key     = new Owner(1, alloc(cluster, 1));
		map.put(key, "v");
		cluster.scanGarbage(ERROR);
		
		assertThat(map.remove(key)).isTrue();
		
		cluster.scanGarbage(ERROR);
	}
	
	@Test
	public void nullValueIsStored() throws IOException{
		var map = open(Cluster.emptyMem());
		map.put("a", null);
		
		assertThat(map.containsKey("a")).isTrue();
		assertThat(map.get("a")).isNull();
		assertThat(map.remove("a")).isTrue();
	}
	
	@Test
	public void getEntryReturnsTheStoredKey() throws IOException{
		var map = open(Cluster.emptyMem());
		map.put(new TaggedKey(1, "stored"), "v");

		var entry = map.getEntry(new TaggedKey(1, "asked"));

		assertThat(((TaggedKey)entry.getKey()).tag).isEqualTo("stored");
		assertThat(entry.getValue()).isEqualTo("v");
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

	@Test
	public void crashConsistency() throws IOException{
		var log     = new WriteLog();
		var cluster = Cluster.init(MemoryData.builder().withOnWrite(log).build());
		var map     = open(cluster);
		var rand    = new Random(31);
		var model   = new HashMap<Object, Object>();

		for(int op = 0; op<400; op++){
			int i   = rand.nextInt(50);
			var key = key(i);
			var old = new HashMap<>(model);

			log.snapshots.clear();
			log.armed = true;
			if(rand.nextInt(3) == 0){
				map.remove(key);
				model.remove(key);
			}else{
				var val = value(cluster, i + op);
				map.put(key, val);
				model.put(key, val);
			}
			log.armed = false;

			for(var snapshot : log.snapshots){
				var crashed = new Cluster(MemoryData.of(snapshot));
				var content = contents(open(crashed));

				assertThat(same(content, old) || same(content, model))
					.as("op %d: crash state is neither before nor after\n%s", op, content)
					.isTrue();
				crashed.scanGarbage(DefragmentManager.FreeFoundAction.NOTHING);
			}
		}
	}

	/**
	 * Removal of nodes whose values were grown in place
	 */
	@Test
	public void crashConsistencyOfChainedNodes() throws IOException{
		var log     = new WriteLog();
		var cluster = Cluster.init(MemoryData.builder().withOnWrite(log).build());
		var map     = open(cluster);
		var model   = new HashMap<Object, Object>();
		
		for(int i = 0; i<40; i++){
			map.put(i, "a");
			model.put(i, "a");
		}
		for(int i = 0; i<40; i++){
			var val = "grown".repeat(40 + i);
			map.put(i, val);
			model.put(i, val);
		}
		
		for(int i = 0; i<40; i++){
			var old = new HashMap<>(model);
			
			log.snapshots.clear();
			log.armed = true;
			map.remove(i);
			log.armed = false;
			model.remove(i);
			
			for(var snapshot : log.snapshots){
				var crashed = new Cluster(MemoryData.of(snapshot));
				var content = contents(open(crashed));
				
				assertThat(same(content, old) || same(content, model)).as("remove %d", i).isTrue();
				crashed.scanGarbage(DefragmentManager.FreeFoundAction.NOTHING);
			}
		}
	}
	
	private enum Op{PUT, PUT_ALL, REMOVE, GET, CLEAR, DEFRAG, REOPEN, ROLLBACK}

	private record Action(Op op, int num, int extra) implements Serializable{
		@Override
		public String toString(){ return op + "-" + num; }
	}

	private static final class State implements Serializable{

		private transient Cluster               cluster;
		private transient IOMap<Object, Object> map;
		private transient Map<Object, Object>   model;

		private State(Cluster cluster) throws IOException{
			this.cluster = cluster;
			map = open(cluster);
			model = contents(map);
		}

		private record Form(byte[] data) implements Serializable{
			@Serial
			private Object readResolve() throws IOException{
				return new State(new Cluster(MemoryData.of(data)));
			}
		}

		@Serial
		private Object writeReplace() throws IOException{
			return new Form(cluster.getSource().readAll());
		}

		@Override
		public boolean equals(Object obj){
			try{
				return obj instanceof State that && Arrays.equals(cluster.getSource().readAll(), that.cluster.getSource().readAll());
			}catch(IOException e){
				throw new UncheckedIOException(e);
			}
		}
		@Override
		public int hashCode(){
			return 0;
		}
	}

	/**
	 * A plain replace does not release chunks owned by the old value and can not know if the new value still uses them
	 */
	private static void dropIfOwner(State s, Object key) throws IOException{
		if(s.model.get(key) instanceof Owner){
			s.map.remove(key);
			s.model.remove(key);
		}
	}

	private static FuzzingRunner<?, ?, IOException> createRunner(int keyRange){
		var env = new FuzzingStateEnv.Marked<State, Action, IOException>(){
			@Override
			public State create(RandomGenerator random, long sequenceIndex, RunMark mark) throws IOException{
				return new State(Cluster.emptyMem());
			}
			@Override
			public void applyAction(State s, long actionIndex, Action action, RunMark mark) throws IOException{
				var key = key(action.num);
				var val = action.op == Op.PUT? value(s.cluster, action.num + action.extra) : null;
				switch(action.op){
					case PUT -> {
						dropIfOwner(s, key);
						s.map.put(key, val);
						s.model.put(key, val);
					}
					case PUT_ALL -> {
						var batch = new HashMap<Object, Object>();
						for(int i = 0; i<=action.extra; i++){
							int k = (action.num + i*11)%keyRange;
							dropIfOwner(s, key(k));
							batch.put(key(k), value(s.cluster, k + i));
						}
						s.map.putAll(batch);
						s.model.putAll(batch);
					}
					case REMOVE -> {
						var had = s.model.containsKey(key);
						s.model.remove(key);
						assertThat(s.map.remove(key)).isEqualTo(had);
					}
					case GET -> {
						assertThat(s.map.containsKey(key)).isEqualTo(s.model.containsKey(key));
						assertThat(Objects.deepEquals(s.map.get(key), s.model.get(key))).isTrue();
						var entry = s.map.getEntry(key);
						assertThat(entry != null).isEqualTo(s.model.containsKey(key));
						if(entry != null){
							assertThat(entry.getKey()).isEqualTo(key);
							assertThat(Objects.deepEquals(entry.getValue(), s.model.get(key))).isTrue();
						}
					}
					case CLEAR -> {
						s.map.clear();
						s.model.clear();
					}
					case DEFRAG -> s.cluster.defragment();
					case REOPEN -> {
						s.cluster = new Cluster(MemoryData.of(s.cluster.getSource().readAll()));
						s.map = open(s.cluster);
					}
					case ROLLBACK -> {
						try(var ignored = s.cluster.getSource().startTransaction()){
							for(int i = 0; i<=action.extra; i++){
								int k = (action.num + i*7)%keyRange;
								if(i%3 == 2) s.map.remove(key(k));
								else s.map.put(key(k), value(s.cluster, k + i + 1));
							}
						}
					}
				}
				assertMatches(s.map, s.model);
				if(actionIndex%3 == 1) s.cluster.scanGarbage(ERROR);
			}
		};

		return new FuzzingRunner<>(
			env,
			RNGEnum.of(Op.class)
			       .chanceFor(Op.CLEAR, 1F/800)
			       .chanceFor(Op.DEFRAG, 1F/60)
			       .chanceFor(Op.REOPEN, 1F/80)
			       .chanceFor(Op.ROLLBACK, 1F/40)
			       .chanceFor(Op.PUT_ALL, 1F/15)
			       .map((e, rand) -> new Action(e, rand.nextInt(keyRange), rand.nextInt(12)))
		);
	}

	private static void runFuzz(String name, int keyRange, int iterations){
		var runner = FuzzingRunner.distributed(() -> createRunner(keyRange));
		stableRunAndSave(Plan.start(runner, 4242, iterations, 1500), name);
	}

	@Test
	public void fuzzMixedSmallRange(){
		runFuzz("hashMixedSmall", 120, 300_000);
	}

	@Test
	public void fuzzMixedLargeRange(){
		runFuzz("hashMixedLarge", 3000, 150_000);
	}
}
