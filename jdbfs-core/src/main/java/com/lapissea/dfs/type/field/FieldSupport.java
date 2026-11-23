package com.lapissea.dfs.type.field;

import com.lapissea.dfs.Utils;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.SupportedPrimitive;
import com.lapissea.dfs.type.VarPool;
import com.lapissea.dfs.type.compilation.WrapperStructs;
import com.lapissea.dfs.type.field.fields.RefField;
import com.lapissea.dfs.type.string.Doc;
import com.lapissea.dfs.type.string.StringifySettings;
import com.lapissea.dfs.type.string.StringifyState;
import com.lapissea.util.NotImplementedException;
import com.lapissea.util.TextUtil;
import com.lapissea.util.UtilL;

import java.lang.reflect.Array;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.lapissea.dfs.SealedUtil.isSealedCached;
import static com.lapissea.dfs.type.field.IOField.*;
import static com.lapissea.dfs.type.field.access.TypeFlag.*;
import static com.lapissea.dfs.type.field.annotations.IONullability.Mode.DEFAULT_IF_NULL;

/**
 * Stores bulk code for basic operations and information for {@link IOField}. Also provides emotional support
 */
public final class FieldSupport{
	static <T extends IOInstance<T>> int hash(IOField<T, ?> field, VarPool<T> ioPool, T instance){
		var acc = field.getAccessor();
		var id  = acc.getTypeID();
		return switch(id){
			case ID_OBJECT -> deepHash(field.get(ioPool, instance));
			case ID_INT -> Integer.hashCode(acc.getInt(ioPool, instance));
			case ID_LONG -> Long.hashCode(acc.getLong(ioPool, instance));
			case ID_DOUBLE -> Double.hashCode(acc.getDouble(ioPool, instance));
			case ID_FLOAT -> Float.hashCode(acc.getFloat(ioPool, instance));
			case ID_SHORT -> Short.hashCode(acc.getShort(ioPool, instance));
			case ID_BYTE -> Byte.hashCode(acc.getByte(ioPool, instance));
			case ID_BOOLEAN -> Boolean.hashCode(acc.getBoolean(ioPool, instance));
			case ID_CHAR -> Character.hashCode(acc.getChar(ioPool, instance));
			default -> throw new IllegalStateException(id + "");
		};
	}
	
	static <T extends IOInstance<T>> boolean compare(IOField<T, ?> field, VarPool<T> ioPool1, T inst1, VarPool<T> ioPool2, T inst2){
		var acc = field.getAccessor();
		var id  = acc.getTypeID();
		return switch(id){
			case ID_OBJECT -> instancesEqualObject(field, ioPool1, inst1, ioPool2, inst2);
			case ID_INT -> acc.getInt(ioPool1, inst1) == acc.getInt(ioPool2, inst2);
			case ID_LONG -> acc.getLong(ioPool1, inst1) == acc.getLong(ioPool2, inst2);
			case ID_DOUBLE -> Double.doubleToLongBits(acc.getDouble(ioPool1, inst1)) == Double.doubleToLongBits(acc.getDouble(ioPool2, inst2));
			case ID_FLOAT -> Float.floatToIntBits(acc.getFloat(ioPool1, inst1)) == Float.floatToIntBits(acc.getFloat(ioPool2, inst2));
			case ID_SHORT -> acc.getShort(ioPool1, inst1) == acc.getShort(ioPool2, inst2);
			case ID_BYTE -> acc.getByte(ioPool1, inst1) == acc.getByte(ioPool2, inst2);
			case ID_BOOLEAN -> acc.getBoolean(ioPool1, inst1) == acc.getBoolean(ioPool2, inst2);
			case ID_CHAR -> acc.getChar(ioPool1, inst1) == acc.getChar(ioPool2, inst2);
			default -> throw new IllegalStateException(id + "");
		};
	}
	
	private static <T extends IOInstance<T>> boolean instancesEqualObject(IOField<T, ?> field, VarPool<T> ioPool1, T inst1, VarPool<T> ioPool2, T inst2){
		var acc  = field.getAccessor();
		var type = acc.getType();
		
		var o1 = field.get(ioPool1, inst1);
		var o2 = field.get(ioPool2, inst2);
		
		if(field.getNullability() == DEFAULT_IF_NULL && (o1 == null || o2 == null)){
			if(o1 == null && o2 == null) return true;
			
			if(IOInstance.isInstance(type)){
				var struct = Struct.ofUnknown(type);
				if(o1 == null) o1 = struct.make();
				else o2 = struct.make();
			}else{
				throw new NotImplementedException(acc.getType() + "");//TODO implement equals of numbers?
			}
		}
		
		return areEqual(o1, o2);
	}
	
	private static boolean areEqual(Object o1, Object o2){
		if(o2 != null){
			if(o2.getClass().isArray()){
				return areArraysEqual(o1, o2);
			}
			if(o2 instanceof Optional<?> p2 && o1 instanceof Optional<?> p1){
				return areEqual(p1.orElse(null), p2.orElse(null));
			}
			if(o2 instanceof Collection<?> c2 && o1 instanceof Collection<?> c1){
				if(c2.size() != c1.size()) return false;
				var i1 = c1.iterator();
				var i2 = c2.iterator();
				while(i1.hasNext()){
					var e1 = i1.next();
					var e2 = i2.next();
					if(!areEqual(e1, e2)){
						return false;
					}
				}
				return true;
			}
		}
		
		return Objects.equals(o1, o2);
	}
	
	private static int deepHash(Object o){
		return switch(o){
			case null -> 0;
			case Object[] arr -> {
				int h = 1;
				for(var e : arr) h = 31*h + deepHash(e);
				yield h;
			}
			case List<?> list -> {
				int h = 1;
				for(var e : list) h = 31*h + deepHash(e);
				yield h;
			}
			case Optional<?> opt -> deepHash(opt.orElse(null));
			case byte[] arr -> Arrays.hashCode(arr);
			case short[] arr -> Arrays.hashCode(arr);
			case int[] arr -> Arrays.hashCode(arr);
			case long[] arr -> Arrays.hashCode(arr);
			case float[] arr -> Arrays.hashCode(arr);
			case double[] arr -> Arrays.hashCode(arr);
			case char[] arr -> Arrays.hashCode(arr);
			case boolean[] arr -> Arrays.hashCode(arr);
			default -> o.hashCode();
		};
	}
	
	private static boolean areArraysEqual(Object o1, Object o2){
		if(Objects.equals(o1, o2)){
			return true;
		}
		if(null == o2 || null == o1) return false;
		
		if(o1 instanceof Object[] arr && o2 instanceof Object[] arr2){
			int len = arr.length;
			if(len != arr2.length){
				return false;
			}
			for(int i = 0; i<len; i++){
				var e1 = arr[i];
				var e2 = arr2[i];
				if(!areEqual(e1, e2)){
					return false;
				}
			}
			return true;
		}
		
		if(o1.getClass() != o2.getClass()){
			return false;
		}
		
		return switch(o1){
			case byte[] arr -> Arrays.equals(arr, (byte[])o2);
			case short[] arr -> Arrays.equals(arr, (short[])o2);
			case int[] arr -> Arrays.equals(arr, (int[])o2);
			case long[] arr -> Arrays.equals(arr, (long[])o2);
			case float[] arr -> Arrays.equals(arr, (float[])o2);
			case double[] arr -> Arrays.equals(arr, (double[])o2);
			case char[] arr -> Arrays.equals(arr, (char[])o2);
			case boolean[] arr -> Arrays.equals(arr, (boolean[])o2);
			default -> throw new NotImplementedException(o1.getClass().getName());
		};
	}
	
	private static final class Arr extends AbstractList<Object>{
		private final Object arr;
		private final int    len;
		private Arr(Object arr, int len){
			this.arr = arr;
			this.len = len;
		}
		@Override
		public Object get(int index){ return Array.get(arr, index); }
		@Override
		public int size(){ return len; }
	}
	
	static <T extends IOInstance<T>> Optional<Doc> instanceToDoc(IOField<T, ?> field, VarPool<T> ioPool, T instance, StringifySettings settings){
		Object val;
		try{
			val = field.get(ioPool, instance);
		}catch(Throwable e){
			return Optional.of(Doc.text(IOFieldTools.corruptedGet(e)));
		}
		
		if(val == null){
			if(field.isNonNullable()){
				return Optional.of(Doc.text(IOFieldTools.UNINITIALIZED_FIELD_SIGN));
			}
			return Optional.empty();
		}
		
		if(val instanceof IOInstance<?> inst){
			return Optional.of(inst.instanceToDoc(settings.withShowName(false)));
		}
		
		if(val.getClass().isArray()){
			val = new Arr(val, Array.getLength(val));
		}
		
		switch(val){
			case Collection<?> data -> {
				if(data.isEmpty()) return Optional.empty();
				return Optional.of(collectionDoc(data, settings));
			}
			case Map<?, ?> data -> {
				if(data.isEmpty()) return Optional.empty();
				return Optional.of(mapDoc(data, settings));
			}
			default -> {
				return Optional.of(Doc.text(settings.doShort()? Utils.toShortString(val) : TextUtil.toString(val)));
			}
		}
	}
	
	public static Doc elementDoc(Object val, StringifySettings settings){
		if(val == null) return Doc.text("null");
		
		if(val instanceof IOInstance<?> inst){
			return inst.instanceToDoc(settings.withShowName(false));
		}
		
		if(val.getClass().isArray()) val = new Arr(val, Array.getLength(val));
		return switch(val){
			case Collection<?> data -> collectionDoc(data, settings);
			case Map<?, ?> data -> mapDoc(data, settings);
			case CharSequence str -> Doc.text('"' + str.toString() + '"');
			default -> Doc.text(settings.doShort()? Utils.toShortString(val) : TextUtil.toString(val));
		};
		
	}
	
	public static Doc mapDoc(Map<?, ?> data, StringifySettings settings){
		if(data.isEmpty()) return Doc.text("{}");
		
		int total   = data.size();
		int cap     = settings.maxCollectionPrint();
		var entries = new ArrayList<Doc>(Math.min(total, cap) + 1);
		
		int shown = 0;
		for(var e : data.entrySet()){
			if(shown>=cap) break;
			entries.add(Doc.concat(elementDoc(e.getKey(), settings), Doc.text(": "), elementDoc(e.getValue(), settings)));
			shown++;
		}
		
		var kept = applyFlatBudget(entries, settings);
		if(total>kept.size()){
			kept = new ArrayList<>(kept);
			kept.add(Doc.text("... " + (total - kept.size()) + " more"));
		}
		
		return mapDoc(kept);
	}
	
	public static Doc mapDoc(List<Doc> entries){
		return bracketedDoc("{", "}", entries);
	}
	
	public static Doc setDoc(List<Doc> elems){
		return bracketedDoc("{", "}", elems);
	}
	
	public static Doc collectionDoc(Collection<?> data, StringifySettings settings){
		if(data.isEmpty()){
			return Doc.text("[]");
		}
		
		int total = data.size();
		int cap   = settings.maxCollectionPrint();
		var elems = new ArrayList<Doc>(Math.min(total, cap) + 1);
		
		int shown = 0;
		for(var o : data){
			if(shown>=cap) break;
			elems.add(elementDoc(o, settings));
			shown++;
		}
		
		var compressed = finishElements(elems, total, settings);
		return collectionDoc(compressed);
	}
	
	public static List<Doc> finishElements(List<Doc> elems, long total, StringifySettings settings){
		var kept       = applyFlatBudget(elems, settings);
		var compressed = compressRepeats(kept, settings);
		
		long shown = kept.size();
		if(total>shown){
			compressed = new ArrayList<>(compressed);
			compressed.add(Doc.text("... " + (total - shown) + " more"));
		}
		return compressed;
	}
	
	private static List<Doc> applyFlatBudget(List<Doc> elems, StringifySettings settings){
		int limit = settings.flatCollectionLimit();
		if(!settings.flat() || limit<=0 || elems.size()<=1){
			return elems;
		}
		
		int used = 0;
		for(int i = 0; i<elems.size(); i++){
			int len = elems.get(i).render(0).length() + 2;
			if(i>0 && used + len>limit){
				return elems.subList(0, i);
			}
			used += len;
		}
		return elems;
	}
	
	public static List<Doc> compressRepeats(List<Doc> elems, StringifySettings settings){
		int threshold = settings.repeatThreshold();
		if(threshold<=0 || elems.size()<=threshold){
			return elems;
		}
		
		var flats = new ArrayList<String>(elems.size());
		for(var d : elems) flats.add(d.render(0));
		
		var result = new ArrayList<Doc>(elems.size());
		for(int i = 0; i<elems.size(); ){
			var flat = flats.get(i);
			int j    = i + 1;
			while(j<elems.size() && flats.get(j).equals(flat)) j++;
			
			int run = j - i;
			if(run>threshold){
				result.add(Doc.text(flat + " (" + run + " times)"));
			}else{
				for(int k = i; k<j; k++) result.add(elems.get(k));
			}
			i = j;
		}
		return result;
	}
	
	public static Doc collectionDoc(List<Doc> elems){
		return bracketedDoc("[", "]", elems);
	}
	
	public static Doc bracketedDoc(String open, String close, List<Doc> elems){
		if(elems.isEmpty()) return Doc.text(open + close);
		if(!StringifyState.enter()) return Doc.text(open + "..." + close);
		try{
			return Doc.group(Doc.concat(
				Doc.text(open),
				Doc.nest(Doc.concat(Doc.softLine(), Doc.join(Doc.concat(Doc.text(","), Doc.line()), elems))),
				Doc.softLine(),
				Doc.text(close)
			));
		}finally{
			StringifyState.exit();
		}
	}
	
	static int typeFlags(IOField<?, ?> field){
		int typeFlags = 0;
		var accessor  = field.getAccessor();
		if(accessor == null) return typeFlags;
		
		if(IOFieldTools.isGenerated(field)){
			typeFlags |= HAS_GENERATED_NAME_FLAG;
		}
		
		var typeGen = accessor.getGenericType(null);
		var type    = accessor.getType();
		if(type == ByteBuffer.class){
			return typeFlags|HAS_NO_POINTERS_FLAG;
		}
		if(type == Optional.class){
			typeGen = IOFieldTools.unwrapOptionalTypeRequired(typeGen);
			type = Utils.typeToRaw(typeGen);
		}
		
		boolean isDynamic = IOFieldTools.isGeneric(accessor) || isSealedCached(type);
		if(isDynamic){
			typeFlags |= DYNAMIC_FLAG;
		}
		
		while(true){
			if(typeGen instanceof Class<?> c){
				if(c.isArray()){
					typeGen = c.componentType();
					continue;
				}
			}
			if(UtilL.instanceOf(Utils.typeToRaw(typeGen), List.class)){
				typeGen = switch(typeGen){
					case Class<?> c -> Object.class;
					case ParameterizedType t -> t.getActualTypeArguments()[0];
					default -> throw new NotImplementedException(typeGen.getClass() + "");
				};
				continue;
			}
			break;
		}
		
		var rawType = Utils.typeToRaw(typeGen);
		
		if(IOInstance.isInstanceOrSealed(rawType)){
			typeFlags |= IO_INSTANCE_FLAG;
			
			if(!IOFieldTools.isGeneric(accessor) && !(field instanceof RefField) && !Struct.canUnknownHavePointers(rawType)){
				typeFlags |= HAS_NO_POINTERS_FLAG;
			}
		}
		if(SupportedPrimitive.isAny(rawType) || rawType.isEnum()){
			if(SupportedPrimitive.isAny(accessor.getType()) || accessor.getType().isEnum()){
				typeFlags |= PRIMITIVE_OR_ENUM_FLAG;
			}else{
				typeFlags |= HAS_NO_POINTERS_FLAG;
			}
		}
		
		if(UtilL.instanceOf(rawType, Type.class)){
			typeFlags |= HAS_NO_POINTERS_FLAG;
		}
		
		if(!(field instanceof RefField) && rawType == String.class || WrapperStructs.isWrapperType(rawType)){
			typeFlags |= HAS_NO_POINTERS_FLAG;
		}
		
		return typeFlags;
	}
}
