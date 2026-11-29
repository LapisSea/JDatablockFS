package com.lapissea.dfs.inspect.display.grid.read;

import com.lapissea.dfs.inspect.display.grid.DataPos;
import com.lapissea.dfs.inspect.display.grid.FieldReader;
import com.lapissea.dfs.io.IO;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.NumberSize;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.IOType;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.fields.RefField;

import java.io.IOException;

public class UnmanagedRefInspectRead extends FieldInspectRead{
	
	@SuppressWarnings({"rawtypes", "unchecked"})
	@Override
	public <T extends IOInstance<T>> FieldReader.Res<T, ?> read(ReadCtx<T> ctx) throws IOException{
		var       refField    = (RefField<T, Object>)ctx.field;
		var       independent = ctx.field instanceof IO.DisabledIO<?>;
		var       start       = ctx.src.getPos();
		Reference ref;
		if(independent){
			ref = refField.getReference(ctx.inst);
			readOrSkip(ctx);
		}else{
			var fixed = ctx.field.getSizeDescriptor().getFixed(WordSpace.BYTE);
			var pointer = fixed.isPresent()?
			              ChunkPointer.read(NumberSize.byBytes(Math.toIntExact(fixed.getAsLong())), ctx.src) :
			              ChunkPointer.DYN_PIPE.readNew(ctx.dataProvider, ctx.src, ctx.genericContext);
			
			ref = pointer.makeReference();
		}
		var                        pos = defaultPos(ctx.src, start, ctx.src.getPos());
		FieldReader.Res<T, Object> res = FieldReader.res(ctx.field, null, pos);
		
		if(ref == null || ref.isNull()) return res;
		
		FieldReader.ResSet<?> refVal;
		try{
			Object value;
			if(independent) value = ctx.getVal();
			else{
				var type = IOType.of(refField.getAccessor().getGenericType(ctx.genericContext));
				
				value = Struct.Unmanaged.ofUnmanaged((Class)ctx.field.getType()).make(ctx.dataProvider, ref.asPtr().dereference(ctx.dataProvider), type);
				
				ctx.field.set(ctx.ioPool, ctx.inst, value);
			}
			
			res = FieldReader.res(ctx.field, value, pos);
			
			var pipe = (StructPipe)refField.getReferencedPipe(ctx.inst);
			var type = value instanceof IOInstance.Unmanaged<?> u? u.getTypeDef() : IOType.of(refField.getAccessor().getGenericType(ctx.genericContext));
			
			refVal = FieldReader.readUnmanaged(ctx.dataProvider, pipe, ref.asPtr(), type, ctx.path + " -> " + ctx.field);
		}catch(IOException|RuntimeException e){
			refVal = failedReference(ctx, DataPos.from(ref), e);
		}
		
		return res.withRef(res.pos(), DataPos.from(ref), ctx.field.getType(), refVal);
	}
}
