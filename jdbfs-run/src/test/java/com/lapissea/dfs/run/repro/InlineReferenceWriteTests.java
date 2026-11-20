package com.lapissea.dfs.run.repro;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.objects.collections.LinkedIOList;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.MemoryWalker;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.annotations.IONullability;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.RefField;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An inline instance allocates what its references point to while it is written. Debug validation used to measure it
 * before that, which can not allocate, so writing one with a new reference through its pipe failed. Storage that
 * measures a value first still can not, and has to say so clearly.
 */
public class InlineReferenceWriteTests{

	@IOValue
	public static class Payload extends IOInstance.Managed<Payload>{
		@IOValue long value;

		public Payload()          { }
		public Payload(long value){ this.value = value; }
	}

	public static class Inner extends IOInstance.Managed<Inner>{
		@IOValue @IOValue.Reference @IONullability(IONullability.Mode.NULLABLE) Payload ref;
		@IOValue long tag;

		public Inner(){ }
		public Inner(Payload ref, long tag){
			this.ref = ref;
			this.tag = tag;
		}
	}

	public static class Plain extends IOInstance.Managed<Plain>{
		@IOValue @IONullability(IONullability.Mode.NULLABLE) Inner inner;
		@IOValue long after;

		public Plain(){ }
	}

	public static class Top extends IOInstance.Managed<Top>{
		@IOValue @IOValue.Reference @IONullability(IONullability.Mode.NULLABLE) Payload ref;
		
		public Top(){ }
	}
	
	public static class Opt extends IOInstance.Managed<Opt>{
		@IOValue Optional<Inner> opt = Optional.empty();
		@IOValue long after;

		public Opt(){ }
	}

	/**
	 * Writes through the pipe into a chunk, then reads it back from a copy of the bytes, so nothing cached can hide
	 * what was stored, and reports the payloads the walk finds.
	 */
	private static <T extends IOInstance<T>> T roundTrip(StructPipe<T> pipe, T value, ArrayList<Long> walked) throws Exception{
		var cluster = Cluster.emptyMem();
		var chunk   = AllocateTicket.bytes(256).submit(cluster);
		try(var io = chunk.io()){
			pipe.write(cluster, io, value);
		}

		var reopened = new Cluster(MemoryData.of(cluster.getSource().readAll()));
		var ref      = chunk.getPtr().makeReference();
		var read     = ref.readNew(reopened, pipe, null);
		new MemoryWalker(reopened, read, ref, pipe, new MemoryWalker.PointerRecord(){
			@Override
			public <I extends IOInstance<I>> int log(Reference instanceReference, I instance, RefField<I, ?> field, Reference valueReference, Holder holder){
				if(instance instanceof Inner inner && inner.ref != null) walked.add(inner.ref.value);
				return MemoryWalker.CONTINUE;
			}
			@Override
			public <I extends IOInstance<I>> int logChunkPointer(Reference instanceReference, I instance, IOField<I, ChunkPointer> field, ChunkPointer value, Holder holder){
				return MemoryWalker.CONTINUE;
			}
		}).walk();
		return read;
	}

	@Test
	public void inlineInstanceWithNewReferenceWrites() throws Exception{
		var plain = new Plain();
		plain.inner = new Inner(new Payload(22), 5);
		plain.after = 77;

		var walked = new ArrayList<Long>();
		var read   = roundTrip(StandardStructPipe.of(Plain.class), plain, walked);
		assertThat(read.after).isEqualTo(77);
		assertThat(read.inner.tag).isEqualTo(5);
		assertThat(read.inner.ref.value).isEqualTo(22);
		assertThat(walked).containsExactly(22L);
	}

	@Test
	public void optionalInstanceWithNewReferenceWrites() throws Exception{
		var opt = new Opt();
		opt.opt = Optional.of(new Inner(new Payload(33), 6));
		opt.after = 88;

		var walked = new ArrayList<Long>();
		var read   = roundTrip(StandardStructPipe.of(Opt.class), opt, walked);
		assertThat(read.after).isEqualTo(88);
		var inner = read.opt.orElseThrow();
		assertThat(inner.tag).isEqualTo(6);
		assertThat(inner.ref.value).isEqualTo(33);
		assertThat(walked).containsExactly(33L);
	}
	
	/// A linked list node measures its value to allocate it, which can not allocate the value's new reference.
	@Test
	public void newReferenceInMeasuredStorageExplains() throws Exception{
		var cluster = Cluster.emptyMem();
		LinkedIOList<Top> list = cluster.roots().request("list", LinkedIOList.class, Top.class);
		var top = new Top();
		top.ref = new Payload(1);
		assertThatThrownBy(() -> list.add(top))
			.hasStackTraceContaining("Top.ref holds a new Payload that is not allocated yet")
			.hasStackTraceContaining("Store the value first");
	}
}
