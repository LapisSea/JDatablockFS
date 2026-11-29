package com.lapissea.dfs.inspect.display.grid.read;

import com.lapissea.dfs.inspect.display.grid.DataPos;
import com.lapissea.dfs.inspect.display.grid.FieldReader;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.type.IOInstance;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@SuppressWarnings({"unchecked", "rawtypes"})
public class SimpleReadInspectRead extends FieldInspectRead{
	
	@Override
	public <T extends IOInstance<T>> FieldReader.Res<T, ?> read(ReadCtx<T> ctx) throws IOException{
		var res = stdRes(ctx);
		
		switch(res.value()){
			case null -> { return res; }
			case Object[] arr -> {
				return withUnmanagedElements(ctx, res, Arrays.asList(arr));
			}
			case List<?> list -> {
				return withUnmanagedElements(ctx, res, list);
			}
			default -> { }
		}
		
		if(!(res.value() instanceof IOInstance<?> instVal)){
			return res;
		}
		
		if(instVal instanceof IOInstance.Unmanaged<?> uInst){
			var unmanagedRes = FieldReader.readUnmanaged(ctx.dataProvider, uInst.getPipe(), uInst.getPointer(), uInst.getTypeDef(), ctx.path + " -> " + ctx.field);
			return res.withRef(res.pos(), DataPos.from(uInst.getPointer()), uInst.getClass(), unmanagedRes);
		}
		
		StructPipe<?> pipe = getStructPipe(ctx, instVal);
		
		var isBuilder = pipe.getType().needsBuilderObj();
		if(isBuilder){
			pipe = pipe.getBuilderPipe();
		}
		var pos   = res.pos();
		var inner = FieldReader.readManaged(ctx.dataProvider, pipe, pos.withoutSize(), ctx.genericContext, ctx.path + " -> " + ctx.field);
		assert inner.pos().equals(pos) : inner.pos() + " != " + pos;
		res = res.withInner(inner);
		
		return res;
	}
	
	private static <T extends IOInstance<T>> FieldReader.Res<T, ?> withUnmanagedElements(ReadCtx<T> ctx, FieldReader.Res<T, ?> res, List<?> values){
		if(values.stream().noneMatch(v -> v instanceof IOInstance.Unmanaged<?>)) return res;
		
		var elements = new ArrayList<FieldReader.Element>();
		
		for(int i = 0; i<values.size(); i++){
			if(!(values.get(i) instanceof IOInstance.Unmanaged<?> u)){
				continue;
			}
			var path = ctx.path + " -> " + ctx.field + "[" + i + "]";
			var ref  = DataPos.from(u.getPointer());
			
			FieldReader.ResSet<?> value;
			try{
				value = FieldReader.readUnmanaged(ctx.dataProvider, (StructPipe)u.getPipe(), u.getPointer(), u.getTypeDef(), path);
			}catch(IOException|RuntimeException e){
				value = failedReference(ctx, ref, e);
			}
			
			var info = new ReferenceInfo(res.pos(), ref, u.getClass(), value);
			elements.add(new FieldReader.Element(i, u, res.pos().withoutSize().withSize(0), 0, 0, null, null, null, info));
		}
		return res.withElements(elements);
	}
}
