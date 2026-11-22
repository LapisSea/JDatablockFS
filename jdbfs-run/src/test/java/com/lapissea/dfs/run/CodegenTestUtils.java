package com.lapissea.dfs.run;

import com.lapissea.dfs.config.ConfigDefs;
import com.lapissea.dfs.core.chunk.Chunk;
import com.lapissea.dfs.exceptions.LockedFlagSet;
import com.lapissea.dfs.io.instancepipe.CheckedPipe;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IOValue;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/// Shared fixtures and helpers for tests of bytecode generated struct pipes.
public final class CodegenTestUtils{
	
	private CodegenTestUtils(){ }
	
	@IOValue
	@StructPipe.Special
	public static class Child extends IOInstance.Managed<Child>{
		@IODependency.VirtualNumSize
		long value;
		
		public Child()          { }
		public Child(long value){ this.value = value; }
	}
	
	@FunctionalInterface
	public interface Check<T>{
		void check(T value) throws IOException;
	}
	
	@FunctionalInterface
	public interface PipeTask{
		void run() throws IOException, LockedFlagSet;
	}
	
	/// Runs the task with only `@Special` pipes generated.
	public static void withSpecialOnly(PipeTask task) throws IOException, LockedFlagSet{
		withOptimization(ConfigDefs.PipeOptimization.SPECIAL_ONLY, task);
	}
	
	/**
	 * Temporary flag values are process-wide, so parallel tests must not restore another test's optimization mode
	 * while its pipes are being constructed.
	 */
	public static void withOptimization(ConfigDefs.PipeOptimization mode, PipeTask task) throws IOException, LockedFlagSet{
		synchronized(ConfigDefs.OPTIMIZED_PIPE){
			try(var ignored = ConfigDefs.OPTIMIZED_PIPE.temporarySet(mode)){
				task.run();
			}
		}
	}
	
	public static StructPipe<?> unwrap(StructPipe<?> pipe){
		if(pipe instanceof CheckedPipe.Standard<?> checked) return checked.getUncheckedPipe();
		if(pipe instanceof CheckedPipe.Fixed<?> checked) return checked.getUncheckedPipe();
		return pipe;
	}
	
	public static void assertGenerated(StructPipe<?> pipe){
		assertThat(unwrap(pipe)).isInstanceOf(StructPipe.SpecializedImplementation.class);
	}
	
	public static <T extends IOInstance<T>> T readInto(StructPipe<T> pipe, Chunk chunk, T value) throws IOException{
		try(var io = chunk.io()){
			pipe.read(chunk.getDataProvider(), io, value, null);
		}
		return value;
	}
}
