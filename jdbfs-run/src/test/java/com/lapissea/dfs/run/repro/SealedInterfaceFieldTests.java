package com.lapissea.dfs.run.repro;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.io.content.ContentOutputBuilder;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.run.SealedFixtures.Sealed;
import com.lapissea.dfs.run.TestUtils;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.MemoryWalker;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.annotations.IOValue;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** A field typed as a sealed interface holds instances, but the interface itself is not one. */
public class SealedInterfaceFieldTests{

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

	@Test
	public void walkFindsPointersInsideASealedField() throws Exception{
		var cluster = Cluster.emptyMem();
		var target  = AllocateTicket.bytes(8).submit(cluster).getPtr();
		cluster.roots().provide("holder", new SealedField(new Sealed.Pointed(target)));
		
		var found = new ArrayList<ChunkPointer>();
		assertThat(cluster.rootWalker(TestUtils.collectChunkPointers(i -> i instanceof Sealed.Pointed, found), false).walk()).isEqualTo(MemoryWalker.CONTINUE);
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
