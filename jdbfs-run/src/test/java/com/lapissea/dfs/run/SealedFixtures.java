package com.lapissea.dfs.run;

import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IOValue;

/// Sealed hierarchies shared by tests of sealed field encoding and walking.
public final class SealedFixtures{
	
	private SealedFixtures(){ }
	
	public abstract static sealed class Element extends IOInstance.Managed<Element> permits First, Second{ }
	
	public static final class First extends Element{
		@IOValue
		public int value;
		public First()         { }
		public First(int value){ this.value = value; }
	}
	
	public static final class Second extends Element{
		@IOValue
		public long value;
		public Second()          { }
		public Second(long value){ this.value = value; }
	}
	
	public sealed interface Sealed{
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
}
