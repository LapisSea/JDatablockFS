package com.lapissea.dfs.run.repro;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.MemoryWalker;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.RefField;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/// An optional managed instance is planned as an inline instance, but its field holds the Optional, not the instance.
public class OptionalInstanceWalkTests{

	@IOValue
	public static class Inner extends IOInstance.Managed<Inner>{
		@IODependency.VirtualNumSize
		private ChunkPointer ptr = ChunkPointer.NULL;
		private long         tag;

		public Inner(){ }
		public Inner(ChunkPointer ptr, long tag){
			this.ptr = ptr;
			this.tag = tag;
		}
	}

	@IOValue
	public static class Holder extends IOInstance.Managed<Holder>{
		private Optional<Inner> opt = Optional.empty();
		private long            after;

		public Holder(){ }
		public Holder(Optional<Inner> opt){
			this.opt = opt;
			after = 77;
		}
	}

	sealed interface Sealed{
		@IOValue
		final class Pointed extends IOInstance.Managed<Pointed> implements Sealed{
			@IODependency.VirtualNumSize
			private ChunkPointer ptr = ChunkPointer.NULL;
			
			public Pointed(){ }
			public Pointed(ChunkPointer ptr){ this.ptr = ptr; }
		}
		
		@IOValue
		final class Plain extends IOInstance.Managed<Plain> implements Sealed{
			private long value;
		}
	}
	
	/// A sealed optional is dynamic, which must not hide that it stores nothing itself.
	@IOValue
	public static class SealedHolder extends IOInstance.Managed<SealedHolder>{
		private Optional<Sealed> opt = Optional.empty();
		
		public SealedHolder(){ }
		public SealedHolder(Optional<Sealed> opt){ this.opt = opt; }
	}
	
	/// Reports the chunk pointers held by optional contents, and optionally moves them.
	private static final class InnerPointers implements MemoryWalker.PointerRecord{
		final         ArrayList<ChunkPointer> found = new ArrayList<>();
		private final ChunkPointer            moveTo;

		InnerPointers(ChunkPointer moveTo){ this.moveTo = moveTo; }

		@Override
		public <T extends IOInstance<T>> int log(Reference instanceReference, T instance, RefField<T, ?> field, Reference valueReference, Holder holder){
			return MemoryWalker.CONTINUE;
		}
		@Override
		public <T extends IOInstance<T>> int logChunkPointer(Reference instanceReference, T instance, IOField<T, ChunkPointer> field, ChunkPointer value, Holder holder){
			if(!(instance instanceof Inner || instance instanceof Sealed.Pointed) || value.isNull()) return MemoryWalker.CONTINUE;
			found.add(value);
			if(moveTo == null) return MemoryWalker.CONTINUE;
			field.set(null, instance, moveTo);
			return MemoryWalker.SAVE|MemoryWalker.CONTINUE;
		}
	}

	@DataProvider
	public Object[][] contents(){
		return new Object[][]{{"empty", false, false}, {"null pointer", true, false}, {"pointer", true, true}};
	}

	@Test(dataProvider = "contents")
	public void walkFindsPointersInsideTheOptional(String name, boolean present, boolean pointer) throws Exception{
		var cluster = Cluster.emptyMem();
		var target  = AllocateTicket.bytes(8).submit(cluster).getPtr();
		cluster.roots().provide("holder", new Holder(present? Optional.of(new Inner(pointer? target : ChunkPointer.NULL, 5)) : Optional.empty()));

		var record = new InnerPointers(null);
		assertThat(cluster.rootWalker(record, false).walk()).isEqualTo(MemoryWalker.CONTINUE);
		assertThat(record.found).isEqualTo(pointer? List.of(target) : List.of());
	}

	/**
	 * Written through its pipe into a chunk and walked from there, because the type DB can not record a field typed
	 * as a sealed interface yet.
	 */
	private static <T extends IOInstance<T>> void assertWalkFinds(Cluster cluster, Class<T> type, T value, ChunkPointer expected) throws Exception{
		var chunk = AllocateTicket.bytes(64).submit(cluster);
		var pipe  = StandardStructPipe.of(type);
		try(var io = chunk.io()){
			pipe.write(cluster, io, value);
		}
		
		var ref    = chunk.getPtr().makeReference();
		var record = new InnerPointers(null);
		var walk   = new MemoryWalker(cluster, ref.readNew(cluster, pipe, null), ref, pipe, record).walk();
		assertThat(walk).isEqualTo(MemoryWalker.CONTINUE);
		assertThat(record.found).containsExactly(expected);
	}
	
	@Test
	public void walkFindsPointersInsideASealedOptional() throws Exception{
		var cluster = Cluster.emptyMem();
		var target  = AllocateTicket.bytes(8).submit(cluster).getPtr();
		assertWalkFinds(cluster, SealedHolder.class, new SealedHolder(Optional.of(new Sealed.Pointed(target))), target);
	}
	
	/// Moving the pointer inside the optional has to be saved back through the optional.
	@Test
	public void movedPointerInsideTheOptionalIsSaved() throws Exception{
		var cluster = Cluster.emptyMem();
		var from    = AllocateTicket.bytes(8).submit(cluster).getPtr();
		var to      = AllocateTicket.bytes(8).submit(cluster).getPtr();
		cluster.roots().provide("holder", new Holder(Optional.of(new Inner(from, 5))));

		var move = new InnerPointers(to);
		// The pointer has a variable size, so rewriting it inline may shift later data and ends the walk after the save.
		assertThat(cluster.rootWalker(move, false).walk()).isEqualTo(MemoryWalker.END);
		assertThat(move.found).containsExactly(from);

		// A copy of the bytes, so nothing cached in this cluster can hide what was saved.
		var reopened = new Cluster(MemoryData.of(cluster.getSource().readAll()));
		var holder   = reopened.roots().require("holder", Holder.class);
		assertThat(holder.after).isEqualTo(77);
		var inner = holder.opt.orElseThrow();
		assertThat(inner.tag).isEqualTo(5);
		assertThat(inner.ptr).isEqualTo(to);
	}
}
