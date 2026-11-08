package com.lapissea.dfs.run;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.core.DefragmentManager;
import com.lapissea.dfs.core.chunk.Chunk;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.objects.collections.ContiguousIOList;
import com.lapissea.dfs.objects.collections.HashIOMap;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.MemoryWalker;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IONullability;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.RefField;
import org.testng.annotations.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static com.lapissea.dfs.type.MemoryWalker.CONTINUE;
import static com.lapissea.dfs.type.MemoryWalker.END;
import static com.lapissea.dfs.type.MemoryWalker.HOLDER_COPY;
import static com.lapissea.dfs.type.MemoryWalker.SAVE;
import static com.lapissea.dfs.type.field.annotations.IONullability.Mode.NULLABLE;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Walks that rewrite, save or end at a chosen pointer, checked against what the walk must leave behind:
 * the events seen up to the chosen one, the stored bytes and the data read back from a reopened cluster.
 */
public class WalkerWriteTests{
	
	@IOValue
	public static class Payload extends IOInstance.Managed<Payload>{
		private long         value;
		private ChunkPointer link = ChunkPointer.NULL;
		public Payload(){ }
		public Payload(long value, ChunkPointer link){
			this.value = value;
			this.link = link;
		}
	}
	
	/**
	 * Read only, so rewriting its pointer has to replace the whole instance
	 */
	@IOValue
	@IOInstance.Order({"tag", "ptr", "label"})
	public static class Pinned extends IOInstance.Managed<Pinned>{
		private final long         tag;
		private final ChunkPointer ptr;
		private final String       label;
		public Pinned(long tag, ChunkPointer ptr, String label){
			this.tag = tag;
			this.ptr = ptr;
			this.label = label;
		}
	}
	
	@IOValue
	public static class Inner extends IOInstance.Managed<Inner>{
		private String       note = "";
		@IODependency.VirtualNumSize
		private ChunkPointer q    = ChunkPointer.NULL;
		private Pinned       pinned;
		public Inner(){ }
	}
	
	@IOValue
	public static class Mid extends IOInstance.Managed<Mid>{
		private String       note = "";
		private Inner        inner;
		@IODependency.VirtualNumSize
		private ChunkPointer p    = ChunkPointer.NULL;
		public Mid(){ }
	}
	
	@IOValue
	public static class Outer extends IOInstance.Managed<Outer>{
		private String    name = "";
		private Mid       mid;
		private Payload[] payloads;
		private long      tail;
		
		@IOValue.Reference
		@IONullability(NULLABLE)
		private Payload refA;
		@IOValue.Reference
		@IONullability(NULLABLE)
		private Payload refNull;
		
		@IOValue.Generic
		@IONullability(NULLABLE)
		private Object dyn;
		
		public Outer(){ }
	}
	
	public static class Duo extends IOInstance.Managed<Duo>{
		@IOValue
		@IOValue.Reference
		@IONullability(NULLABLE)
		private Payload      a;
		@IOValue
		@IOValue.Reference
		@IONullability(NULLABLE)
		private Payload      b;
		@IOValue
		private ChunkPointer raw = ChunkPointer.NULL;
		public Duo(){ }
	}
	
	/**
	 * Holds references inside an inline child, written with its pipe in to a chunk of its own
	 */
	@IOValue
	public static class RefParent extends IOInstance.Managed<RefParent>{
		private String note = "";
		private Duo    duo;
		private Duo    second;
		public RefParent(){ }
	}
	
	enum Mode{
		/**
		 * Observe, ending at the chosen event
		 */
		END_AT(false, false, true),
		/**
		 * Ask for a save at the chosen event and continue
		 */
		SAVE_AT(true, false, false),
		/**
		 * Ask for a save at the chosen event and end
		 */
		SAVE_END_AT(true, false, true),
		/**
		 * Rewrite the chosen pointer to its own value and continue. Read only fields go through a holder copy
		 */
		REWRITE_AT(true, true, false),
		/**
		 * Rewrite the chosen pointer to its own value and end
		 */
		REWRITE_END_AT(true, true, true),
		/**
		 * Move the chosen raw pointer to a far chunk, or the chosen reference to a far copy of its data, and continue.
		 * The larger value needs more bytes, so a varying size field grows and an inline parent has to save as a whole
		 */
		RELOCATE_AT(true, true, false),
		/**
		 * Move the chosen pointer or reference far away and end
		 */
		RELOCATE_END_AT(true, true, true);
		
		final boolean save, rewrite, end;
		Mode(boolean save, boolean rewrite, boolean end){
			this.save = save;
			this.rewrite = rewrite;
			this.end = end;
		}
		boolean relocates(){ return this == RELOCATE_AT || this == RELOCATE_END_AT; }
	}
	
	/**
	 * Records events and acts only on the chosen one, every other event continues untouched
	 */
	static final class ScriptedRecord implements MemoryWalker.PointerRecord{
		private final Mode         mode;
		private final int          chosen;
		private final ChunkPointer far;
		private final DataProvider provider;
		final         List<String> events = new ArrayList<>();
		/**
		 * The chunk whose pointer got moved and where it got moved to, if anything moved
		 */
		ChunkPointer relocatedFrom, relocatedTo;
		
		ScriptedRecord(Mode mode, int chosen, ChunkPointer far, DataProvider provider){
			this.mode = mode;
			this.chosen = chosen;
			this.far = far;
			this.provider = provider;
		}
		static ScriptedRecord observer(){
			return new ScriptedRecord(Mode.END_AT, Integer.MAX_VALUE, null, null);
		}
		
		/**
		 * The copy is allocated after the far chunk, so its pointer needs more bytes than the original
		 */
		private Reference copyFar(Reference ref) throws IOException{
			byte[] data;
			try(var io = ref.getPtr().dereference(provider).io()){
				data = io.readRemaining();
			}
			var copy = AllocateTicket.bytes(Math.max(1, data.length)).submit(provider);
			try(var io = copy.io()){
				io.write(data);
			}
			relocatedFrom = ref.getPtr();
			relocatedTo = copy.getPtr();
			return new Reference(copy.getPtr(), ref.getOffset());
		}
		
		private boolean isChosen(){
			return events.size() - 1 == chosen;
		}
		private int flow(){
			return mode.end? END : CONTINUE;
		}
		
		@Override
		public <T extends IOInstance<T>> int log(Reference instanceReference, T instance, RefField<T, ?> field, Reference valueReference, Holder holder) throws IOException{
			events.add("ref " + instanceReference + " " + instance.getClass().getSimpleName() + "#" + field.getName() + " -> " + valueReference);
			if(!isChosen()) return CONTINUE;
			if(mode.rewrite){
				field.setReference(instance, mode.relocates()? copyFar(valueReference) : valueReference);
			}
			return (mode.save? SAVE : 0)|flow();
		}
		@Override
		public <T extends IOInstance<T>> int logChunkPointer(Reference instanceReference, T instance, IOField<T, ChunkPointer> field, ChunkPointer value, Holder holder){
			events.add("ptr " + instanceReference + " " + instance.getClass().getSimpleName() + "#" + field.getName() + " -> " + value);
			if(!isChosen()) return CONTINUE;
			if(mode.rewrite){
				// A chunk's next pointer is part of the chain, so it only gets rewritten in place
				var relocate = mode.relocates() && !(instance instanceof Chunk) && !value.isNull();
				var newValue = relocate? far : value;
				if(relocate){
					relocatedFrom = value;
					relocatedTo = far;
				}
				if(field.isReadOnly()){
					holder.value = newValue;
					return HOLDER_COPY|flow();
				}
				field.set(null, instance, newValue);
			}
			return (mode.save? SAVE : 0)|flow();
		}
	}
	
	/**
	 * A freshly built cluster and the walks a scripted run is made of
	 */
	interface WalkFixture{
		Cluster cluster();
		/**
		 * A free chunk whose pointer needs more bytes than any placed one
		 */
		ChunkPointer far();
		int walkCount();
		int walk(int index, MemoryWalker.PointerRecord rec) throws IOException;
		/**
		 * The fixture's data, read from a reopened cluster
		 */
		String readBack(Cluster reopened) throws IOException;
	}
	
	interface FixtureSource{
		WalkFixture build() throws IOException;
	}
	
	private record Snapshot(List<List<String>> events, String bytes, String data){ }
	
	private static Snapshot observe(WalkFixture fix) throws IOException{
		var events = new ArrayList<List<String>>();
		for(int w = 0; w<fix.walkCount(); w++){
			var rec = ScriptedRecord.observer();
			fix.walk(w, rec);
			events.add(List.copyOf(rec.events));
		}
		var bytes = HexFormat.of().formatHex(fix.cluster().getSource().readAll());
		var data  = fix.readBack(TestUtils.reopenMem(fix.cluster()));
		return new Snapshot(events, bytes, data);
	}
	
	private static String target(String event){
		return event.substring(event.lastIndexOf(" -> ") + 4);
	}
	/**
	 * Targets of the owned events. Others belong to cluster metadata, which allocations are free to change
	 */
	private static List<String> targets(List<List<String>> events, Predicate<String> owned){
		return events.stream().flatMap(List::stream).filter(owned).map(WalkerWriteTests::target).sorted().toList();
	}
	private static String unrelocate(String data, ChunkPointer to, ChunkPointer from){
		return data.replaceAll(Pattern.quote(to.toString()) + "(?!\\d)", from.toString());
	}
	private static String relocateTarget(String target, ChunkPointer from, ChunkPointer to){
		var plus = target.indexOf('+');
		var ptr  = plus == -1? target : target.substring(0, plus);
		if(!ptr.equals(from.toString())) return target;
		return plus == -1? to.toString() : to + target.substring(plus);
	}
	
	/**
	 * Acts at every chosen event of every walk in every mode, each on a fresh fixture.
	 * A walk that only rewrites values to themselves must leave the stored bytes as they were.
	 * A relocation must leave the data intact, with only the moved pointer changed.
	 *
	 * @param owned events from the fixture's own data. Only their pointers get moved, moving others would corrupt
	 *              metadata the fixture does not own
	 * @param actOn events to act at
	 * @return how many scripted runs were checked
	 */
	static int checkScripted(String context, FixtureSource source, Predicate<String> owned, Predicate<String> actOn) throws IOException{
		var base = observe(source.build());
		assertThat(observe(source.build())).as(context + " building twice must give identical clusters").isEqualTo(base);
		
		int runs = 0;
		for(var mode : Mode.values()){
			for(int w = 0; w<base.events.size(); w++){
				var baseEvents = base.events.get(w);
				for(int k = 0; k<baseEvents.size(); k++){
					var event = baseEvents.get(k);
					if(!actOn.test(event)) continue;
					if(mode.relocates() && !owned.test(event)) continue;
					checkRun(context + " " + mode + " walk " + w + " at event " + k + " (" + event + ")", source, owned, base, mode, w, k);
					runs++;
				}
			}
		}
		return runs;
	}
	
	private static void checkRun(String ctx, FixtureSource source, Predicate<String> owned, Snapshot base, Mode mode, int walk, int chosen) throws IOException{
		var fix     = source.build();
		var records = new ArrayList<ScriptedRecord>();
		var results = new ArrayList<Integer>();
		for(int w = 0; w<fix.walkCount(); w++){
			var rec = w == walk? new ScriptedRecord(mode, chosen, fix.far(), fix.cluster()) : ScriptedRecord.observer();
			records.add(rec);
			try{
				results.add(fix.walk(w, rec));
			}catch(Throwable e){
				throw new AssertionError(ctx + ": walk " + w + " failed", e);
			}
		}
		var acted = records.get(walk);
		var from  = acted.relocatedFrom;
		var to    = acted.relocatedTo;
		
		var baseEvents = base.events.get(walk);
		assertThat(acted.events.subList(0, Math.min(acted.events.size(), chosen + 1)))
			.as(ctx + " events up to the chosen one").isEqualTo(baseEvents.subList(0, chosen + 1));
		var res   = results.get(walk);
		var ended = (res&END) != 0;
		if(mode.end){
			assertThat(ended).as(ctx + " walk must end, result " + res).isTrue();
			assertThat(acted.events).as(ctx + " ended walk events").hasSize(chosen + 1);
		}else if(!mode.save){
			assertThat(ended).as(ctx + " walk must continue, result " + res).isFalse();
		}else if(ended){
			// An inline instance can not always save itself. Its parent saves instead and ends the walk,
			// right away for a field of varying size, or once the rest of the instance is walked
			// Past a move, the walk goes on in the moved data
			var seen = from == null? acted.events : acted.events.stream().map(e -> unrelocate(e, to, from)).toList();
			assertThat(seen.size()).as(ctx + " ended walk event count").isLessThanOrEqualTo(baseEvents.size());
			assertThat(seen).as(ctx + " ended walk events").isEqualTo(baseEvents.subList(0, seen.size()));
		}
		
		var after = observe(fix);
		if(from == null){
			for(int w = 0; w<records.size(); w++){
				if(ended && w == walk) continue;
				assertThat(records.get(w).events).as(ctx + " events of walk " + w).isEqualTo(base.events.get(w));
			}
			assertThat(after.events).as(ctx + " events of a later walk").isEqualTo(base.events);
			assertThat(after.bytes).as(ctx + " stored bytes").isEqualTo(base.bytes);
			assertThat(after.data).as(ctx + " reopened data").isEqualTo(base.data);
		}else{
			// Placed pointers are unique, so every report of the moved one comes from the same storage
			var expected = targets(base.events, owned).stream().map(t -> relocateTarget(t, from, to)).sorted().toList();
			assertThat(expected).as(ctx + " expected pointers").isNotEqualTo(targets(base.events, owned));
			assertThat(targets(after.events, owned)).as(ctx + " pointers of a later walk").isEqualTo(expected);
			assertThat(unrelocate(after.data, to, from)).as(ctx + " reopened data, with the move undone").isEqualTo(base.data);
		}
	}
	
	private static ChunkPointer alloc(Cluster c, List<ChunkPointer> targets) throws IOException{
		var ptr = AllocateTicket.bytes(24).submit(c).getPtr();
		targets.add(ptr);
		return ptr;
	}
	
	private record Built(Cluster cluster, List<ChunkPointer> targets, RefParent refParent, Reference refParentRef, ChunkPointer far)
		implements WalkFixture{
		@Override
		public int walkCount(){ return 2; }
		@Override
		public int walk(int index, MemoryWalker.PointerRecord rec) throws IOException{
			return switch(index){
				case 0 -> cluster.rootWalker(rec, false).walk();
				case 1 -> {
					// A rewritten read only field replaces the instance only in storage, so later walks must read it back
					var pipe   = StandardStructPipe.of(RefParent.class);
					var stored = refParentRef.readNew(cluster, pipe, null);
					yield new MemoryWalker(cluster, stored, refParentRef, pipe, rec).walk();
				}
				default -> throw new IndexOutOfBoundsException(index);
			};
		}
		@Override
		public String readBack(Cluster re) throws IOException{
			return re.roots().request("outer", Outer.class).toString() + "\n" +
			       re.roots().request("list", ContiguousIOList.class, Payload.class).toString() + "\n" +
			       re.roots().request("map", HashIOMap.class, String.class, Payload.class).toString() + "\n" +
			       refParentRef.readNew(re, StandardStructPipe.of(RefParent.class), null).toString();
		}
	}
	
	@SuppressWarnings("unchecked")
	private static Built build() throws IOException{
		var c       = Cluster.emptyMem();
		var targets = new ArrayList<ChunkPointer>();
		
		var inner = new Inner();
		inner.note = "inner note that varies the offset";
		inner.q = alloc(c, targets);
		inner.pinned = new Pinned(77, alloc(c, targets), "pinned");
		
		var mid = new Mid();
		mid.note = "mid";
		mid.inner = inner;
		mid.p = alloc(c, targets);
		
		var outer = new Outer();
		outer.name = "outer";
		outer.mid = mid;
		outer.payloads = new Payload[]{new Payload(1, alloc(c, targets)), new Payload(2, ChunkPointer.NULL), new Payload(3, alloc(c, targets))};
		outer.tail = 0xABCDEF;
		// Roots can not be stored with set references, list elements carry those
		outer.dyn = new Payload(5, alloc(c, targets));
		c.roots().provide("outer", outer);
		
		ContiguousIOList<Payload> list = c.roots().request("list", ContiguousIOList.class, Payload.class);
		list.add(new Payload(10, alloc(c, targets)));
		list.add(new Payload(11, ChunkPointer.NULL));
		list.add(new Payload(12, alloc(c, targets)));
		
		HashIOMap<String, Payload> map = c.roots().request("map", HashIOMap.class, String.class, Payload.class);
		map.put("a", new Payload(20, alloc(c, targets)));
		map.put("b", new Payload(21, ChunkPointer.NULL));
		
		// Roots and lists can not store new references, so these are written with the pipe
		var refParent = new RefParent();
		refParent.note = "ref parent";
		refParent.duo = new Duo();
		refParent.duo.a = new Payload(30, alloc(c, targets));
		refParent.duo.raw = alloc(c, targets);
		refParent.second = new Duo();
		refParent.second.b = new Payload(31, alloc(c, targets));
		// Writing each child alone allocates its references, measuring the parent can not allocate
		for(var duo : List.of(refParent.duo, refParent.second)){
			try(var io = AllocateTicket.bytes(64).submit(c).io()){
				StandardStructPipe.of(Duo.class).write(c, io, duo);
			}
		}
		var refChunk = AllocateTicket.bytes(256).submit(c);
		try(var io = refChunk.io()){
			StandardStructPipe.of(RefParent.class).write(c, io, refParent);
		}
		
		// Past 64 KiB a pointer needs more bytes than any of the targets
		AllocateTicket.bytes(70_000).submit(c);
		var far = AllocateTicket.bytes(24).submit(c).getPtr();
		
		return new Built(c, targets, refParent, refChunk.getPtr().makeReference(), far);
	}
	
	/**
	 * Only the fixture's own raw pointers point at chunks that are free to move
	 */
	private static boolean isFixtureEvent(String event){
		return event.contains(" Payload#") || event.contains(" Pinned#") || event.contains(" Inner#") ||
		       event.contains(" Mid#") || event.contains(" Outer#") || event.contains(" Duo#") || event.contains(" RefParent#");
	}
	
	@Test
	void scriptedWalks() throws IOException{
		var runs = checkScripted("fixture", WalkerWriteTests::build, WalkerWriteTests::isFixtureEvent, e -> true);
		assertThat(runs).as("the fixture must report pointers").isGreaterThan(30*Mode.values().length);
	}
	
	@Test
	void fixtureReportsEveryTarget() throws IOException{
		var b        = build();
		var reported = targets(observe(b).events, WalkerWriteTests::isFixtureEvent);
		for(var target : b.targets){
			assertThat(reported).as("target " + target).contains(target.toString());
		}
	}
	
	/**
	 * Moving every target keeps the data, with each pointer swapped for its destination
	 */
	@Test
	void defragmentMovesKeepData() throws IOException{
		var b    = build();
		var base = observe(b);
		
		var moves = new HashMap<String, String>();
		for(var target : b.targets){
			var move = DefragmentManager.moveReference(b.cluster, target, t -> t);
			move.toDest(target).ifPresent(dest -> moves.put(target.toString(), dest.toString()));
		}
		assertThat(moves).as("some targets must move").isNotEmpty();
		
		var after    = observe(b);
		var expected = targets(base.events, WalkerWriteTests::isFixtureEvent).stream().map(t -> movedTarget(moves, t)).sorted().toList();
		assertThat(targets(after.events, WalkerWriteTests::isFixtureEvent)).as("pointers after moving").isEqualTo(expected);
		
		var data = after.data;
		for(Map.Entry<String, String> e : moves.entrySet()){
			assertThat(data).as("moved pointer " + e.getKey()).contains(e.getValue());
		}
	}
	
	/**
	 * A reference target is printed as pointer+offset, only its pointer moves
	 */
	private static String movedTarget(Map<String, String> moves, String target){
		var plus = target.indexOf('+');
		var ptr  = plus == -1? target : target.substring(0, plus);
		var dest = moves.get(ptr);
		if(dest == null) return target;
		return plus == -1? dest : dest + target.substring(plus);
	}
	
	/**
	 * Relocating only covers inline parents resizing if some raw pointers have no fixed size
	 */
	@Test
	@SuppressWarnings({"unchecked", "rawtypes"})
	void fixturePointersVaryInSize(){
		for(Class type : List.<Class>of(Mid.class, Inner.class)){
			var link = (IOField<?, ?>)Struct.of(type, Struct.STATE_DONE).getFields().byType(ChunkPointer.class).getFirst();
			assertThat(link.getSizeDescriptor().hasFixed()).as(type.getSimpleName() + "." + link.getName() + " size is fixed").isFalse();
		}
	}
}
