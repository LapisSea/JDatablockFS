package com.lapissea.dfs.inspect.display.grid.read;

import com.lapissea.dfs.inspect.display.grid.DataPos;
import com.lapissea.dfs.inspect.display.grid.FieldReader;
import com.lapissea.dfs.io.bit.BitUtils;
import com.lapissea.dfs.io.bit.EnumUniverse;
import com.lapissea.dfs.io.bit.FlagReader;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.objects.NumberSize;
import com.lapissea.dfs.objects.text.AutoText;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.fields.CollectionAdapter;
import com.lapissea.dfs.type.field.fields.reflection.IOFieldEnumCollection;
import com.lapissea.dfs.type.field.fields.reflection.IOFieldFloatArray;
import com.lapissea.dfs.type.field.fields.reflection.InstanceCollection;
import com.lapissea.dfs.type.field.fields.reflection.wrappers.IOFieldInlineString;
import com.lapissea.dfs.type.field.fields.reflection.wrappers.IOFieldStringCollection;

import java.io.IOException;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;

public final class CollectionInspectRead extends FieldInspectRead{
	public static final int MAX_ELEMENTS = 10_000;
	
	public static boolean supports(IOField<?, ?> field){
		return field instanceof IOFieldFloatArray<?> || field instanceof IOFieldEnumCollection<?, ?, ?> ||
		       field instanceof IOFieldStringCollection<?, ?> || field instanceof IOFieldInlineString<?> ||
		       field instanceof InstanceCollection.InlineField<?, ?, ?> || field instanceof InstanceCollection.ReferenceField<?, ?, ?>;
	}
	
	@Override
	@SuppressWarnings({"rawtypes", "unchecked"})
	public <T extends IOInstance<T>> FieldReader.Res<T, ?> read(ReadCtx<T> ctx) throws IOException{
		var res = stdRes(ctx);
		if(res.value() == null) return res;
		
		var start = res.pos().withoutSize();
		
		if(ctx.field instanceof IOFieldInlineString){
			return res.withInner(FieldReader.readManaged(ctx.dataProvider, AutoText.Info.PIPE, start, null, ctx.path));
		}
		
		if(ctx.field instanceof InstanceCollection.ReferenceField refField){
			var ref = refField.getReference(ctx.inst);
			if(ref == null || ref.isNull()) return res;
			start = DataPos.from(ref);
			res = res.withRef(res.pos(), start, ctx.field.getType(), FieldReader.ResSet.empty());
		}
		
		var values   = res.value();
		int size     = values instanceof List list? list.size() : Array.getLength(values);
		var elements = new ArrayList<FieldReader.Element>(Math.min(size, MAX_ELEMENTS) + 1);
		
		try(var io = start.open(ctx.dataProvider)){
			long base = io.getPos();
			
			if(ctx.field instanceof InstanceCollection.ReferenceField){
				var  num   = FlagReader.readSingle(io, NumberSize.FLAG_INFO);
				long count = num.read(io);
				
				if(count != size){
					throw new IOException("Collection length mismatch: " + count + " != " + size);
				}
			}
			
			for(int i = 0; i<Math.min(size, MAX_ELEMENTS); i++){
				Object                value       = values instanceof List list? list.get(i) : Array.get(values, i);
				long                  offset      = io.getPos() - base;
				FieldReader.ResSet<?> inner       = null;
				int                   bitOffset   = 0, bitSize = 0;
				long                  bytes;
				DataPos.Sized         header      = null;
				String                headerValue = null;
				
				if(ctx.field instanceof IOFieldFloatArray){
					io.skipExact(4);
					bytes = 4;
				}else if(ctx.field instanceof IOFieldEnumCollection){
					int  bits     = EnumUniverse.ofUnknown(((Enum)value).getDeclaringClass()).bitSize;
					long firstBit = (long)i*bits;
					
					offset = firstBit/8;
					bitOffset = (int)(firstBit%8);
					bitSize = bits;
					
					bytes = BitUtils.bitsToBytes(bitOffset + bits);
				}else if(ctx.field instanceof IOFieldStringCollection){
					AutoText.Info.PIPE.skip(ctx.dataProvider, io, null);
					
					bytes = io.getPos() - base - offset;
					
					inner = FieldReader.readManaged(ctx.dataProvider, AutoText.Info.PIPE, start.addOffset(offset), null, ctx.path + "[" + i + "]");
				}else{
					var adapter = ((CollectionAdapter.CollectionContainer)ctx.field).getCollectionAddapter();
					var codec   = adapter.getElementIO();
					var decoded = (IOInstance)codec.read(ctx.dataProvider, io, ctx.field.makeContext(ctx.genericContext));
					
					bytes = io.getPos() - base - offset;
					
					if(decoded != null){
						StructPipe pipe = StandardStructPipe.of(decoded.getThisStruct());
						long       body = pipe.calcUnknownSize(ctx.dataProvider, decoded, WordSpace.BYTE);
						if(pipe.getType().needsBuilderObj()) pipe = pipe.getBuilderPipe();
						inner = FieldReader.readFields(ctx.dataProvider, pipe, start.addOffset(offset + bytes - body), ctx.genericContext, ctx.path + "[" + i + "]");
						if(bytes>body){
							header = start.addOffset(offset).withSize(bytes - body);
							headerValue = codec instanceof CollectionAdapter.ElementIOImpl.SealedTypeImpl? decoded.getClass().getSimpleName() : null;
						}
					}
				}
				
				elements.add(new FieldReader.Element(i, value, start.addOffset(offset).withSize(bytes), bitOffset, bitSize, inner, header, headerValue));
			}
			if(size>MAX_ELEMENTS){
				elements.add(new FieldReader.Element(MAX_ELEMENTS, "… " + (size - MAX_ELEMENTS) + " more elements", start.withSize(0), 0, 0, null));
			}
		}
		return res.withElements(elements);
	}
}
