package com.lapissea.dfs.run.repro;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.io.content.ContentOutputBuilder;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.MemoryWalker;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.RefField;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** A field typed as a sealed interface holds instances, but the interface itself is not one. */
public class SealedInterfaceFieldTests{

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

	sealed interface NoPointers{
		@IOValue
		final class A extends IOInstance.Managed<A> implements NoPointers{
			private long a;
		}

		@IOValue
		final class B extends IOInstance.Managed<B> implements NoPointers{
			private int b;
		}
	}

	@IOValue
	public static class SealedField extends IOInstance.Managed<SealedField>{
		private Sealed val = new Sealed.Plain();

		public SealedField(){ }
		public SealedField(Sealed val){ this.val = val; }
	}

	@IOValue
	public static class NoPointersField extends IOInstance.Managed<NoPointersField>{
		private NoPointers val = new NoPointers.A();
	}

	/// The value lives in the IO pool, in the optional's companion field.
	@IOValue
	public static class SealedOptional extends IOInstance.Managed<SealedOptional>{
		private Optional<Sealed> opt = Optional.empty();

		public SealedOptional(){ }
		public SealedOptional(Optional<Sealed> opt){ this.opt = opt; }
	}

	@Test
	public void sealedFieldCanHavePointers(){
		assertThat(Struct.of(SealedField.class).getCanHavePointers()).isTrue();
	}

	@Test
	public void sealedFieldWithoutPointersHasNone(){
		assertThat(Struct.of(NoPointersField.class).getCanHavePointers()).isFalse();
	}

	/** Written through its pipe, because the type DB can not record a field typed as a sealed interface yet. */
	@Test
	public void walkFindsPointersInsideASealedField() throws Exception{
		var cluster = Cluster.emptyMem();
		var target  = AllocateTicket.bytes(8).submit(cluster).getPtr();
		var chunk   = AllocateTicket.bytes(64).submit(cluster);
		var pipe    = StandardStructPipe.of(SealedField.class);
		try(var io = chunk.io()){
			pipe.write(cluster, io, new SealedField(new Sealed.Pointed(target)));
		}

		var found = new ArrayList<ChunkPointer>();
		var ref   = chunk.getPtr().makeReference();
		var walk = new MemoryWalker(cluster, ref.readNew(cluster, pipe, null), ref, pipe, new MemoryWalker.PointerRecord(){
			@Override
			public <T extends IOInstance<T>> int log(Reference instanceReference, T instance, RefField<T, ?> field, Reference valueReference, Holder holder){
				return MemoryWalker.CONTINUE;
			}
			@Override
			public <T extends IOInstance<T>> int logChunkPointer(Reference instanceReference, T instance, IOField<T, ChunkPointer> field, ChunkPointer value, Holder holder){
				if(instance instanceof Sealed.Pointed) found.add(value);
				return MemoryWalker.CONTINUE;
			}
		}).walk();

		assertThat(walk).isEqualTo(MemoryWalker.CONTINUE);
		assertThat(found).containsExactly(target);
	}

	/// A pointer that is not null has a size, so a sealed value read from the wrong pool would measure empty.
	@Test
	public void sealedValueInTheIOPoolMeasuresWhatItWrites() throws Exception{
		var provider = DataProvider.newVerySimpleProvider();
		var target   = AllocateTicket.bytes(8).submit(provider).getPtr();
		var pipe     = StandardStructPipe.of(SealedOptional.class);
		var value    = new SealedOptional(Optional.of(new Sealed.Pointed(target)));

		var measured = pipe.calcUnknownSize(provider, value, WordSpace.BYTE);
		var out      = new ContentOutputBuilder();
		pipe.write(provider, out, value);

		assertThat(measured).isEqualTo(out.size());
	}
}
