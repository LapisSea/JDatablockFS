package com.lapissea.dfs.inspect.display.grid.read;

import com.lapissea.dfs.inspect.display.grid.DataPos;
import com.lapissea.dfs.inspect.display.grid.FieldReader;
import com.lapissea.dfs.io.IO;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.fields.RefField;

import java.io.IOException;

public class ManagedRefInspectRead extends FieldInspectRead{
	
	@Override
	public <T extends IOInstance<T>> FieldReader.Res<T, ?> read(ReadCtx<T> ctx) throws IOException{
		var start    = ctx.src.getPos();
		var refField = (RefField<T, Object>)ctx.field;
		if(ctx.field instanceof IO.DisabledIO<?>){
			ctx.src.skip(ctx.field.getSizeDescriptor().calcUnknown(ctx.ioPool, ctx.dataProvider, ctx.inst, WordSpace.BYTE));
		}else ctx.field.skip(ctx.ioPool, ctx.dataProvider, ctx.src, ctx.inst, ctx.genericContext);
		var res = FieldReader.res(ctx.field, null, defaultPos(ctx.src, start, ctx.src.getPos()));
		var ref = refField.getReference(ctx.inst);
		if(ref == null || ref.isNull()) return res;
		var                   refPos = DataPos.from(ref);
		FieldReader.ResSet<?> refVal;
		try{
			var pipe = refField.getReferencedPipe(ctx.inst);
			if(pipe instanceof StructPipe<?> structPipe){
				if(structPipe.getType().needsBuilderObj()){
					refVal = FieldReader.readFields(ctx.dataProvider, structPipe.getBuilderPipe(), refPos, ctx.genericContext, ctx.path + " -> " + ctx.field);
				}else refVal = FieldReader.readFields(ctx.dataProvider, structPipe, refPos, ctx.genericContext, ctx.path + " -> " + ctx.field);
				res = FieldReader.res(ctx.field, refVal.value(), res.pos());
			}else{
				// Primitive dynamic references still use their own codec.
				try(var src = refPos.open(ctx.dataProvider)){
					var value = pipe.readNew(ctx.dataProvider, src, ctx.genericContext);
					res = FieldReader.res(ctx.field, value, res.pos());
				}
				refVal = FieldReader.ResSet.empty();
			}
		}catch(IOException|RuntimeException e){
			refVal = failedReference(ctx, refPos, e);
		}
		return res.withRef(res.pos(), refPos, ctx.field.getType(), refVal);
	}
}
