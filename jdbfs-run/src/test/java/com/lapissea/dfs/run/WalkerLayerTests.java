package com.lapissea.dfs.run;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.objects.collections.ContiguousIOList;
import com.lapissea.dfs.objects.collections.HashIOMap;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.MemoryWalker;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IONullability;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.RefField;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.io.IOException;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.lapissea.dfs.type.field.annotations.IONullability.Mode.NULLABLE;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Walks structures composed from layers, each of which reaches its child through a different kind of edge.
 * Every composition is checked for pointer completeness and for walks that act on its pointers.
 */
public class WalkerLayerTests{
	
	@IOValue
	public static class Leaf extends IOInstance.Managed<Leaf>{
		private long         tag;
		@IODependency.VirtualNumSize
		private ChunkPointer ptr = ChunkPointer.NULL;
		public Leaf(){ }
	}
	
	@IOValue
	public static class FixedLeaf extends IOInstance.Managed<FixedLeaf>{
		private ChunkPointer ptr = ChunkPointer.NULL;
		public FixedLeaf(){ }
	}
	
	@IOValue
	@IOInstance.Order({"tag", "ptr", "label"})
	public static class Frozen extends IOInstance.Managed<Frozen>{
		private final long         tag;
		private final ChunkPointer ptr;
		private final String       label;
		public Frozen(long tag, ChunkPointer ptr, String label){
			this.tag = tag;
			this.ptr = ptr;
			this.label = label;
		}
	}
	
	@IOValue
	public static class Box extends IOInstance.Managed<Box>{
		private String       note = "";
		@IOValue.Generic
		@IONullability(NULLABLE)
		private Object       child;
		@IODependency.VirtualNumSize
		private ChunkPointer p    = ChunkPointer.NULL;
		public Box(){ }
	}
	
	@IOValue
	public static class RefBox extends IOInstance.Managed<RefBox>{
		@IOValue.Reference
		@IOValue.Generic
		@IONullability(NULLABLE)
		private Object       child;
		private ChunkPointer p = ChunkPointer.NULL;
		public RefBox(){ }
	}
	
	@IOValue
	public static class Outer extends IOInstance.Managed<Outer>{
		private String pad = "";
		private Box    box;
		private long   tail;
		public Outer(){ }
	}
	
	@IOValue
	public static class Arr extends IOInstance.Managed<Arr>{
		private Box[] boxes;
		public Arr(){ }
	}
	
	@IOValue
	public static class ListHolder extends IOInstance.Managed<ListHolder>{
		private List<Box> boxes;
		private long      tail;
		public ListHolder(){ }
	}
	
	@IOValue
	@IOInstance.Order({"ptr", "child"})
	public static class FrozenBox extends IOInstance.Managed<FrozenBox>{
		private final ChunkPointer ptr;
		@IOValue.Generic
		@IONullability(NULLABLE)
		private final Object       child;
		public FrozenBox(ChunkPointer ptr, Object child){
			this.ptr = ptr;
			this.child = child;
		}
	}
	
	/**
	 * How a layer reaches the layer below it
	 */
	public enum Layer{
		/**
		 * Inline dynamic value
		 */
		BOX,
		/**
		 * Reference to a dynamic value
		 */
		REF_BOX,
		/**
		 * Concrete inline struct that holds a {@link #BOX}
		 */
		OUTER,
		/**
		 * Inline array of boxes, one of them holding the child
		 */
		ARRAY,
		/**
		 * Inline list of boxes, one of them holding the child
		 */
		INLINE_LIST,
		/**
		 * Unmanaged list as a dynamic value, its element holding the child
		 */
		LIST,
		/**
		 * Unmanaged map as a dynamic value, its value holding the child
		 */
		MAP,
		/**
		 * Read only struct, so its pointer is rewritten by replacing it
		 */
		FROZEN_BOX,
		/**
		 * Reference to a generic value that is itself an unmanaged list, its element holding the child
		 */
		REF_LIST,
		/**
		 * Dynamic value that is an array of the child's own type, a single constant element layout
		 */
		ARRAY_VALUE,
		/**
		 * Dynamic value that is a mutable list holding a box and then the child itself
		 */
		LIST_VALUE,
		/**
		 * Dynamic value that is an unmodifiable list, so replacing an element replaces the list
		 */
		UNMODIFIABLE_LIST_VALUE,
		/**
		 * Dynamic value that is an array of mixed types and nulls, each element after a type header
		 */
		MIXED_VALUE,
		/**
		 * Dynamic value that is an array holding an unmanaged list as a pointer
		 */
		UNMANAGED_VALUE,
		/**
		 * Reference to a dynamic value that is an array, stored in a chunk of its own
		 */
		REF_ARRAY_VALUE,
		/**
		 * Array stored as an element of a list of unknown element type
		 */
		OBJECT_LIST_VALUE
	}
	
	public enum LeafKind{
		/**
		 * Varying size pointer
		 */
		PTR,
		/**
		 * Fixed size pointer
		 */
		FIXED,
		/**
		 * Read only pointer holder
		 */
		FROZEN,
		/**
		 * No pointer at all
		 */
		NONE
	}
	
	/**
	 * Layers from the outermost to the innermost, then the leaf
	 */
	public record Composition(List<Layer> layers, LeafKind leaf){
		@Override
		public String toString(){
			return layers.stream().map(Enum::name).map(n -> n + " > ").collect(Collectors.joining()) + leaf;
		}
	}
	
	/**
	 * Pointers placed below these layers are known to be missed by the walker, so completeness
	 * does not expect them. Remove a layer from here once the walker reaches through it.
	 * Inline instance collections and generic references used to be listed here, the walker now reaches through them.
	 */
	public static final Set<Layer> KNOWN_GAPS = Set.of();
	
	/**
	 * Collection elements can not store new references, so a {@link Layer#REF_BOX} can not be built below
	 * a {@link Layer#LIST} or {@link Layer#MAP}
	 */
	private static boolean isBuildable(List<Layer> layers){
		var inCollection = false;
		for(var layer : layers){
			if(layer == Layer.LIST || layer == Layer.MAP) inCollection = true;
			else if((layer == Layer.REF_BOX || layer == Layer.REF_LIST || layer == Layer.REF_ARRAY_VALUE) && inCollection) return false;
		}
		return true;
	}
	
	@DataProvider(parallel = true)
	public static Object[][] compositions(){
		var result = new ArrayList<Object[]>();
		
		for(var leaf : LeafKind.values()){
			var layerLists = new ArrayList<List<Layer>>();
			layerLists.add(List.of());
			
			for(var a : Layer.values()){
				layerLists.add(List.of(a));
				for(var b : Layer.values()){
					layerLists.add(List.of(a, b));
				}
			}
			
			for(var layers : layerLists){
				if(isBuildable(layers)) result.add(new Object[]{new Composition(layers, leaf)});
			}
		}
		
		return result.toArray(Object[][]::new);
	}
	
	private static final class Builder{
		final Cluster            cluster   = Cluster.emptyMem();
		final List<ChunkPointer> placed    = new ArrayList<>();
		/**
		 * Pointers the walker is known to miss, see {@link #KNOWN_GAPS}
		 */
		final Set<ChunkPointer>  unreached = new HashSet<>();
		Reference lastWritten;
		private int collections;
		
		ChunkPointer alloc() throws IOException{
			var ptr = AllocateTicket.bytes(24).submit(cluster).getPtr();
			placed.add(ptr);
			return ptr;
		}
		
		/**
		 * Writing a value on its own allocates its references. A parent's size can only be measured
		 * once every inline child has its references, so values are written as soon as they are made.
		 */
		<T extends IOInstance<T>> T materialize(T value) throws IOException{
			var chunk = AllocateTicket.bytes(64).submit(cluster);
			try(var io = chunk.io()){
				StandardStructPipe.of(value.getThisStruct()).write(cluster, io, value);
			}
			lastWritten = chunk.getPtr().makeReference();
			return value;
		}
		
		Object leaf(LeafKind kind) throws IOException{
			return switch(kind){
				case PTR -> {
					var l = new Leaf();
					l.tag = 1;
					l.ptr = alloc();
					yield materialize(l);
				}
				case FIXED -> {
					var l = new FixedLeaf();
					l.ptr = alloc();
					yield materialize(l);
				}
				case FROZEN -> materialize(new Frozen(2, alloc(), "frozen"));
				case NONE -> materialize(new Leaf());
			};
		}
		
		Box box(Object child, boolean pointer) throws IOException{
			var b = new Box();
			b.note = "box " + collections;
			b.child = child;
			if(pointer) b.p = alloc();
			return materialize(b);
		}
		
		@SuppressWarnings("unchecked")
		Object wrap(Layer layer, Object child) throws IOException{
			return switch(layer){
				case BOX -> box(child, true);
				case REF_BOX -> {
					if(KNOWN_GAPS.contains(Layer.REF_BOX)) unreached.addAll(placed);
					var r = new RefBox();
					r.child = child;
					r.p = alloc();
					yield materialize(r);
				}
				case OUTER -> {
					var o = new Outer();
					o.pad = "padding that shifts the box";
					o.box = box(child, true);
					o.tail = 3;
					yield materialize(o);
				}
				case ARRAY -> {
					var a = new Arr();
					a.boxes = new Box[]{box(null, true), box(child, false), box(null, false)};
					if(KNOWN_GAPS.contains(Layer.ARRAY)) unreached.addAll(placed);
					yield materialize(a);
				}
				case LIST -> {
					ContiguousIOList<Box> list = cluster.roots().request("list" + collections++, ContiguousIOList.class, Box.class);
					list.add(box(child, true));
					list.add(box(null, false));
					yield box(list, false);
				}
				case MAP -> {
					HashIOMap<String, Box> map = cluster.roots().request("map" + collections++, HashIOMap.class, String.class, Box.class);
					map.put("child", box(child, true));
					map.put("empty", box(null, false));
					yield box(map, false);
				}
				case FROZEN_BOX -> materialize(new FrozenBox(alloc(), child));
				case INLINE_LIST -> {
					if(KNOWN_GAPS.contains(Layer.INLINE_LIST)) unreached.addAll(placed);
					var h = new ListHolder();
					h.boxes = new ArrayList<>(List.of(box(null, true), box(child, false)));
					h.tail = 4;
					yield materialize(h);
				}
				case ARRAY_VALUE -> {
					var array = (Object[])Array.newInstance(child.getClass(), 1);
					array[0] = child;
					yield box(array, true);
				}
				case LIST_VALUE -> box(new ArrayList<>(List.of(box(null, true), child)), false);
				case UNMODIFIABLE_LIST_VALUE -> box(List.of(child), true);
				case MIXED_VALUE -> box(new Object[]{"text before", null, box(null, true), child, 5L}, false);
				case UNMANAGED_VALUE -> {
					ContiguousIOList<Box> list = cluster.roots().request("unmanagedValue" + collections++, ContiguousIOList.class, Box.class);
					list.add(box(child, true));
					yield box(new Object[]{list}, false);
				}
				case REF_ARRAY_VALUE -> {
					var r = new RefBox();
					r.child = new Object[]{box(null, true), box(child, false)};
					r.p = alloc();
					yield materialize(r);
				}
				case OBJECT_LIST_VALUE -> {
					ContiguousIOList<Object> list = cluster.roots().request("objectList" + collections++, ContiguousIOList.class, Object.class);
					list.add(new Object[]{box(null, true), box(child, false)});
					yield box(list, false);
				}
				case REF_LIST -> {
					if(KNOWN_GAPS.contains(Layer.REF_LIST)) unreached.addAll(placed);
					ContiguousIOList<Box> list = cluster.roots().request("refList" + collections++, ContiguousIOList.class, Box.class);
					list.add(box(child, true));
					var r = new RefBox();
					r.child = list;
					r.p = alloc();
					yield materialize(r);
				}
			};
		}
	}
	
	/**
	 * Roots can not hold references, so the composed value lives in a chunk of its own and gets walked
	 * directly. The root walk still covers the cluster and the collections, which are roots.
	 */
	private record Built(
		Cluster cluster, List<ChunkPointer> placed, Set<ChunkPointer> unreached,
		IOInstance<?> top, Reference topRef, ChunkPointer far
	) implements WalkerWriteTests.WalkFixture{
		@SuppressWarnings({"unchecked", "rawtypes"})
		int walkTop(MemoryWalker.PointerRecord rec) throws IOException{
			StandardStructPipe pipe = StandardStructPipe.of((Class)top.getClass());
			return new MemoryWalker(cluster, (IOInstance)top, topRef, pipe, rec).walk();
		}
		
		/**
		 * A rewritten read only field replaces the instance only in storage, so later walks must read it back
		 */
		@SuppressWarnings({"unchecked", "rawtypes"})
		int walkStoredTop(MemoryWalker.PointerRecord rec) throws IOException{
			StandardStructPipe pipe   = StandardStructPipe.of((Class)top.getClass());
			var                stored = topRef.readNew(cluster, pipe, null);
			return new MemoryWalker(cluster, (IOInstance)stored, topRef, pipe, rec).walk();
		}
		
		@Override
		public int walkCount(){ return 2; }
		@Override
		public int walk(int index, MemoryWalker.PointerRecord rec) throws IOException{
			return switch(index){
				case 0 -> cluster.rootWalker(rec, false).walk();
				case 1 -> walkStoredTop(rec);
				default -> throw new IndexOutOfBoundsException(index);
			};
		}
		@Override
		@SuppressWarnings({"unchecked", "rawtypes"})
		public String readBack(Cluster reopened) throws IOException{
			return topRef.readNew(reopened, StandardStructPipe.of((Class)top.getClass()), null).toString();
		}
	}
	
	@SuppressWarnings("unchecked")
	private static Built build(Composition comp) throws IOException{
		var b    = new Builder();
		var node = b.leaf(comp.leaf);
		for(var layer : comp.layers.reversed()){
			node = b.wrap(layer, node);
		}
		
		// Past 64 KiB a pointer needs more bytes than any placed one
		AllocateTicket.bytes(70_000).submit(b.cluster);
		var far = AllocateTicket.bytes(24).submit(b.cluster).getPtr();
		return new Built(b.cluster, List.copyOf(b.placed), Set.copyOf(b.unreached), (IOInstance<?>)node, b.lastWritten, far);
	}
	
	@Test(dataProvider = "compositions")
	void everyPlacedPointerIsReported(Composition comp) throws Exception{
		var reported = new HashSet<ChunkPointer>();
		var rec = new MemoryWalker.PointerRecord(){
			@Override
			public <T extends IOInstance<T>> int log(Reference instanceReference, T instance, RefField<T, ?> field, Reference valueReference, Holder holder){
				reported.add(valueReference.getPtr());
				return MemoryWalker.CONTINUE;
			}
			@Override
			public <T extends IOInstance<T>> int logChunkPointer(Reference instanceReference, T instance, IOField<T, ChunkPointer> field, ChunkPointer value, Holder holder){
				reported.add(value);
				return MemoryWalker.CONTINUE;
			}
		};
		var b = build(comp);
		b.cluster.rootWalker(rec, false).walk();
		b.walkTop(rec);
		
		var expected = new ArrayList<>(b.placed);
		expected.removeAll(b.unreached);
		assertThat(reported).as(comp + " reported pointers").containsAll(expected);
	}
	
	/**
	 * Events from this test's own layers, the cluster metadata is covered by {@link WalkerWriteTests}
	 */
	private static boolean isLayerEvent(String event){
		return event.contains(" Leaf#") || event.contains(" FixedLeaf#") || event.contains(" Frozen#") ||
		       event.contains(" Box#") || event.contains(" RefBox#") || event.contains(" FrozenBox#") || event.contains(" ListHolder#");
	}
	
	@Test(dataProvider = "compositions")
	void deferredSavesSurviveEndingTheWalk(Composition comp) throws Exception{
		WalkerWriteTests.checkDeferredSaves(comp.toString(), () -> build(comp), WalkerLayerTests::isLayerEvent);
	}
	
	@Test(dataProvider = "compositions")
	void scriptedWalksKeepData(Composition comp) throws Exception{
		var runs = WalkerWriteTests.checkScripted(comp.toString(), () -> build(comp), WalkerLayerTests::isLayerEvent, WalkerLayerTests::isLayerEvent);
		if(runs == 0){
			assertThat(comp.layers).as(comp + " must report events from its layers").isEmpty();
		}
	}
	
	/**
	 * Fails once a gap is fixed, so its exemption gets removed instead of hiding a regression
	 */
	@Test
	void knownGapsAreStillGaps() throws Exception{
		for(var gap : KNOWN_GAPS){
			var comp     = new Composition(List.of(gap), LeafKind.PTR);
			var b        = build(comp);
			var reported = new ArrayList<String>();
			var rec      = MemoryWalker.PointerRecord.of(r -> reported.add(r.getPtr().toString()));
			b.cluster.rootWalker(rec, false).walk();
			b.walkTop(rec);
			var leafPtr = b.placed.getFirst().toString();
			assertThat(reported).as(gap + " is listed as a gap, but the leaf pointer under it was reported").doesNotContain(leafPtr);
		}
	}
	
	/**
	 * A NONE leaf under no layers has no pointers of its own, every other composition does
	 */
	@Test
	void compositionsPlacePointers() throws Exception{
		Set<String> empty = new HashSet<>();
		for(var row : compositions()){
			var comp = (Composition)row[0];
			if(build(comp).placed.isEmpty()) empty.add(comp.toString());
		}
		assertThat(empty).containsExactly(new Composition(List.of(), LeafKind.NONE).toString());
	}
}
