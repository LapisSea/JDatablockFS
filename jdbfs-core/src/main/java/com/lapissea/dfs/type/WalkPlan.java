package com.lapissea.dfs.type;

import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.StoragePool;
import com.lapissea.dfs.type.field.fields.reflection.InstanceCollection;
import com.lapissea.iterableplus.Iters;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import static com.lapissea.dfs.type.WalkPlan.StepKind.*;

/**
 * The pointer walk of one pipe's fields, resolved once so {@link MemoryWalker} only follows prepared steps.
 * Every step owns the field it acts on, so nothing has to be kept in sync with a separate field iterator.
 */
public final class WalkPlan{
	
	public enum DynamicWalk{
		NONE, INLINE, REFERENCE
	}
	
	public enum StepKind{
		
		/**
		 * Advance the offset by a size known up front. Consecutive fixed fields are merged
		 */
		SKIP_FIXED,
		/**
		 * Advance the offset by a field whose size depends on the instance
		 */
		SKIP_SIZED,
		/**
		 * Mark {@link Step#guardId} as skipped when the guard field holds a null value
		 */
		NULL_GUARD,
		/**
		 * A {@link com.lapissea.dfs.type.field.fields.RefField}: log its reference, then walk the target
		 */
		REFERENCE,
		/**
		 * A value whose type is only known at runtime: an unmanaged instance, or an inline instance
		 */
		DYNAMIC,
		/**
		 * A raw {@link com.lapissea.dfs.objects.ChunkPointer}
		 */
		CHUNK_PTR,
		/**
		 * An inline instance, or an array of them, that may contain pointers
		 */
		INLINE,
		/**
		 * An inline array or list of instances, written back to back
		 */
		COLLECTION,
	}
	
	public static final class Step{
		final StepKind      kind;
		/**
		 * null only for a merged {@link StepKind#SKIP_FIXED}
		 */
		final IOField<?, ?> field;
		final long          fixedBytes;
		/**
		 * If the field size is added to the offset after a pointer step
		 */
		final boolean       advance;
		/**
		 * Static fields of an unmanaged instance get their pipes from the instance
		 */
		final boolean       unmanagedField;
		/**
		 * For {@link StepKind#NULL_GUARD} the guard to set, otherwise the guard that skips this step or -1
		 */
		final int           guardId;
		
		private Step(StepKind kind, IOField<?, ?> field, long fixedBytes, boolean advance, boolean unmanagedField, int guardId){
			this.kind = kind;
			this.field = field;
			this.fixedBytes = fixedBytes;
			this.advance = advance;
			this.unmanagedField = unmanagedField;
			this.guardId = guardId;
		}
		
		private Step withAdvance(boolean advance){
			return new Step(kind, field, fixedBytes, advance, unmanagedField, guardId);
		}
		
		@Override
		public String toString(){
			var name = switch(kind){
				case SKIP_FIXED -> "SKIP_FIXED(" + fixedBytes + " bytes)";
				case NULL_GUARD -> "NULL_GUARD#" + guardId;
				default -> kind.toString();
			};
			
			var b = new StringBuilder(name);
			
			if(field != null) b.append(' ').append(field.getName());
			if(kind != NULL_GUARD && guardId>=0) b.append(" if !#").append(guardId);
			if(isPointerKind(kind) && !advance) b.append(" (no advance)");
			
			return b.toString();
		}
	}
	
	/**
	 * Receives a struct's fields in order, classified by how they may hold pointers.
	 * Every call except {@link #nullGuard}, {@link #endFlow} and {@link #unmanagedRest} consumes one field.
	 */
	public static final class Builder{
		
		private final int                         unmanagedFieldsStart;
		private final List<Step>                  steps         = new ArrayList<>();
		private final Map<IOField<?, ?>, Integer> pendingGuards = new HashMap<>();
		private       int                         fieldIndex;
		private       int                         guardCount;
		private       Boolean                     unmanagedRest;
		
		/**
		 * @param unmanagedFieldsStart index of the first static unmanaged field, or the field count when there are none
		 */
		public Builder(int unmanagedFieldsStart){
			this.unmanagedFieldsStart = unmanagedFieldsStart;
		}
		
		public void skipField(IOField<?, ?> field){
			var guard = takeGuard(field);
			var unm   = isUnmanaged();
			var fixed = field.getSizeDescriptor().getFixed(WordSpace.BYTE);
			fieldIndex++;
			
			if(fixed.isEmpty()){
				steps.add(new Step(SKIP_SIZED, field, 0, false, unm, guard));
				return;
			}
			var bytes = fixed.getAsLong();
			if(guard == -1 && !steps.isEmpty() && steps.getLast() instanceof Step last &&
			   last.kind == SKIP_FIXED && last.guardId == -1 && Long.MAX_VALUE - last.fixedBytes>=bytes){
				steps.set(steps.size() - 1, new Step(SKIP_FIXED, null, last.fixedBytes + bytes, false, false, -1));
				return;
			}
			steps.add(new Step(SKIP_FIXED, guard == -1? null : field, bytes, false, unm, guard));
		}
		
		/**
		 * Called before the guard's own classification. The target comes after the guard
		 */
		public void nullGuard(IOField<?, ?> guard, int guardIndex, IOField<?, ?> target, int targetIndex){
			if(targetIndex<=guardIndex) throw new IllegalArgumentException("Guard target must come after the guard");
			var id = guardCount++;
			if(pendingGuards.put(target, id) != null) throw new IllegalStateException(target + " is guarded twice");
			steps.add(new Step(NULL_GUARD, guard, 0, false, isUnmanaged(), id));
		}
		
		public void potentialReference(IOField<?, ?> field){ pointer(INLINE, field); }
		public void referenceField(IOField<?, ?> field)    { pointer(REFERENCE, field); }
		public void chunkPointer(IOField<?, ?> field)      { pointer(CHUNK_PTR, field); }
		public void dynamic(IOField<?, ?> field){
			pointer(field instanceof InstanceCollection.InlineField? COLLECTION : DYNAMIC, field);
		}
		
		private void pointer(StepKind kind, IOField<?, ?> field){
			var guard = takeGuard(field);
			steps.add(new Step(kind, field, 0, true, isUnmanaged(), guard));
			fieldIndex++;
		}
		
		public void endFlow(){
			requireOpen();
			// Trailing skips can not influence anything after the last pointer
			while(!steps.isEmpty() && isSkipKind(steps.getLast().kind)){
				steps.removeLast();
			}
			// Nothing reads the offset after the last pointer, so its size is not computed
			if(!steps.isEmpty() && isPointerKind(steps.getLast().kind)){
				steps.set(steps.size() - 1, steps.getLast().withAdvance(false));
			}
			unmanagedRest = false;
		}
		
		/**
		 * Ends the declared fields. The unmanaged instance walks its dynamic fields after them
		 */
		public void unmanagedRest(){
			requireOpen();
			unmanagedRest = true;
		}
		
		public WalkPlan build(){
			if(unmanagedRest == null) throw new IllegalStateException("Plan was not ended");
			if(!pendingGuards.isEmpty()) throw new IllegalStateException("Guard targets were never reached: " + pendingGuards.keySet());
			return new WalkPlan(steps.toArray(Step[]::new), guardCount, unmanagedRest);
		}
		
		private int takeGuard(IOField<?, ?> field){
			requireOpen();
			var id = pendingGuards.remove(field);
			return id == null? -1 : id;
		}
		private boolean isUnmanaged(){
			return fieldIndex>=unmanagedFieldsStart;
		}
		private void requireOpen(){
			if(unmanagedRest != null) throw new IllegalStateException("Plan already ended");
		}
	}
	
	static boolean isSkipKind(StepKind kind){
		return kind == SKIP_FIXED || kind == SKIP_SIZED;
	}
	static boolean isPointerKind(StepKind kind){
		return kind.ordinal()>=REFERENCE.ordinal();
	}
	
	final Step[]  steps;
	final int     guardCount;
	/// If the walked unmanaged instance continues with its dynamic fields
	final boolean unmanagedRest;
	/// If the walked plan needs to call generators for fields
	final boolean needsGeneratedFields;
	
	private WalkPlan(Step[] steps, int guardCount, boolean unmanagedRest){
		this.steps = steps;
		this.guardCount = guardCount;
		this.unmanagedRest = unmanagedRest;
		this.needsGeneratedFields = Iters.of(steps).anyMatch(s -> {
			if(s.kind == SKIP_SIZED) return true;
			return isPointerKind(s.kind) && (s.advance || s.field != null && s.field.isVirtual(StoragePool.IO));
		});
	}
	
	public boolean measures(){ return needsGeneratedFields; }
	
	@Override
	public String toString(){
		var j = new StringJoiner(", ", "[", unmanagedRest? ", UNMANAGED_REST]" : "]");
		for(var s : steps) j.add(s.toString());
		return j.toString();
	}
}
