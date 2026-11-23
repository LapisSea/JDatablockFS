package com.lapissea.dfs.run;

import com.lapissea.dfs.SyntheticParameterizedType;
import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.io.ValueStorage;
import com.lapissea.dfs.io.instancepipe.BaseFixedStructPipe;
import com.lapissea.dfs.io.instancepipe.FixedStructPipe;
import com.lapissea.dfs.io.instancepipe.FixedVaryingStructPipe;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.NumberSize;
import com.lapissea.dfs.objects.collections.ContiguousIOList;
import com.lapissea.dfs.objects.collections.HashIOMap;
import com.lapissea.dfs.objects.collections.IOHashSet;
import com.lapissea.dfs.objects.collections.IOList;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.objects.collections.IOSet;
import com.lapissea.dfs.objects.collections.IOTreeSet;
import com.lapissea.dfs.objects.collections.LinkedIOList;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.IOType;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.SupportedPrimitive;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.Annotations;
import com.lapissea.dfs.type.field.VaryingSize;
import com.lapissea.dfs.type.field.annotations.IOCompression;
import com.lapissea.dfs.type.field.annotations.IODependency;
import com.lapissea.dfs.type.field.annotations.IONullability;
import com.lapissea.dfs.type.field.annotations.IOUnsafeValue;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.jorth.ClassDefinition;
import com.lapissea.jorth.exceptions.MalformedJorth;
import com.lapissea.jorth.lang.ClassName;
import com.lapissea.jorth.lang.type.ClassType;
import com.lapissea.jorth.lang.type.Visibility;
import org.testng.annotations.Test;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.lapissea.dfs.core.DefragmentManager.FreeFoundAction.ERROR;
import static com.lapissea.dfs.run.TypeCoverageTests.Mode.*;
import static com.lapissea.dfs.run.TypeCoverageTests.Trait.*;
import static com.lapissea.dfs.type.StagedInit.STATE_DONE;
import static com.lapissea.dfs.type.field.annotations.IONullability.Mode.NULLABLE;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every supported value type stored every way the library can store it. Each case round trips, checks the measured size
 * where a pipe writes it, reopens the cluster from a byte copy and checks for garbage.
 */
public class TypeCoverageTests{
	
	@IOValue
	public static final class Flat extends IOInstance.Managed<Flat>{
		public int     a;
		public double  b;
		public boolean c;
		public Flat(){ }
		public Flat(int a, double b, boolean c){
			this.a = a;
			this.b = b;
			this.c = c;
		}
	}
	
	public static final class RefInst extends IOInstance.Managed<RefInst>{
		@IOValue
		@IOValue.Reference
		@IONullability(NULLABLE)
		public Flat child;
		public RefInst()          { }
		public RefInst(Flat child){ this.child = child; }
	}
	
	@IOValue
	public static final class Nested extends IOInstance.Managed<Nested>{
		public Flat inner;
		@IODependency.VirtualNumSize
		public long id;
		public Nested(){ }
		public Nested(Flat inner, long id){
			this.inner = inner;
			this.id = id;
		}
	}
	
	@IOInstance.Order({"x", "label"})
	public interface Point extends IOInstance.Def<Point>{
		int x();
		String label();
		static Point of(int x, String label){ return IOInstance.Def.of(Point.class, x, label); }
	}
	
	public sealed interface Shape{
		@IOValue
		final class Circle extends IOInstance.Managed<Circle> implements Shape{
			public float r;
			public Circle()       { }
			public Circle(float r){ this.r = r; }
		}
		
		@IOValue
		final class Square extends IOInstance.Managed<Square> implements Shape{
			public int    side;
			public String name;
			public Square(){ }
			public Square(int side, String name){
				this.side = side;
				this.name = name;
			}
		}
	}
	
	public enum Small{A, B, C}
	
	private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
	
	private static final Class<?> WIDE_ENUM;
	
	static{
		Class<?> result;
		try{
			var def = new ClassDefinition(TypeCoverageTests.class.getClassLoader());
			def.name(ClassName.dotted(TypeCoverageTests.class.getPackageName() + ".TypeCoverageWideEnum")).type(ClassType.ENUM);
			for(int i = 0; i<300; i++){
				def.enumConstant("E" + i);
			}
			result = LOOKUP.defineClass(def.getClassFile());
		}catch(MalformedJorth|IllegalAccessException e){
			throw new RuntimeException(e);
		}
		WIDE_ENUM = result;
	}
	
	enum Trait{
		PRIMITIVE, BOXED, COMPARABLE, ENUM, INSTANCE, SEALED, UNMANAGED, ARRAY, PARAMETERIZED, OPTIONAL,
		/// Only meaningful with a field annotation
		FIELD_ONLY,
		/// Needs @IOUnsafeValue on a field of its own type
		UNSAFE,
		/// Equality is identity or depends on mutable state
		NO_VALUE_EQ,
		/// Accepted by @IOValue.Reference
		REFERENCEABLE,
		/// Some field has no fixed size form
		NO_FIXED
	}
	
	interface ValueGen{
		Object make(DataProvider provider) throws IOException;
	}
	
	record TypeSpec(String name, Type type, List<ValueGen> values, Set<Trait> traits, List<Annotation> fieldAnnotations){
		boolean is(Trait t){ return traits.contains(t); }
		Type boxed(){
			return type instanceof Class<?> c && c.isPrimitive()? SupportedPrimitive.get(c).orElseThrow().wrapper : type;
		}
		List<Object> make(DataProvider provider) throws IOException{
			var res = new ArrayList<>(values.size());
			for(var v : values) res.add(v.make(provider));
			return res;
		}
	}
	
	enum Mode{
		PLAIN("field", true),
		NULLABLE_FIELD("nullable field", true),
		GENERIC("generic field", true),
		REFERENCE("reference field", true),
		ARRAY_FIELD("array field", true),
		LIST_FIELD("List field", true),
		OPTIONAL_FIELD("Optional field", true),
		FIXED_VARYING("FixedVaryingStructPipe field", true),
		ROOT("root", false),
		CONTIGUOUS_LIST("ContiguousIOList element", false),
		LINKED_LIST("LinkedIOList element", false),
		MAP_KEY("HashIOMap key", false),
		MAP_VALUE("HashIOMap value", false),
		HASH_SET("IOHashSet element", false),
		TREE_SET("IOTreeSet element", false);
		
		final String  label;
		final boolean holder;
		Mode(String label, boolean holder){
			this.label = label;
			this.holder = holder;
		}
	}
	
	record Case(TypeSpec type, Mode mode){
		String name(){ return type.name + " × " + mode.label; }
		@Override
		public String toString(){ return name(); }
	}
	
	private static ValueGen[] consts(Object... values){
		return Arrays.stream(values).<ValueGen>map(v -> p -> v).toArray(ValueGen[]::new);
	}
	private static TypeSpec spec(String name, Type type, Set<Trait> traits, ValueGen... values){
		return new TypeSpec(name, type, List.of(values), traits, List.of());
	}
	private static TypeSpec spec(String name, Type type, Set<Trait> traits, List<Annotation> anns, ValueGen... values){
		return new TypeSpec(name, type, List.of(values), traits, anns);
	}
	private static Set<Trait> traits(Trait... t){
		var s = EnumSet.noneOf(Trait.class);
		s.addAll(List.of(t));
		return s;
	}
	private static Type param(Class<?> raw, Type... args){ return SyntheticParameterizedType.of(raw, List.of(args)); }
	
	private static final String LONG_STR = IntStream.range(0, 300).mapToObj(i -> "" + (char)('a' + i%26)).collect(Collectors.joining());
	private static final String UNICODE  = "žluťoučký kůň 中文 😀🎉";
	
	private static List<TypeSpec> types(){
		var P = traits(PRIMITIVE, COMPARABLE);
		var types = new ArrayList<TypeSpec>(List.of(
			spec("boolean", boolean.class, P, consts(false, true)),
			spec("byte", byte.class, P, consts((byte)0, Byte.MIN_VALUE, Byte.MAX_VALUE)),
			spec("short", short.class, P, consts((short)0, Short.MIN_VALUE, Short.MAX_VALUE)),
			spec("char", char.class, P, consts('a', '\0', '\uFFFF')),
			spec("int", int.class, P, consts(0, -1, Integer.MIN_VALUE, Integer.MAX_VALUE)),
			spec("long", long.class, P, consts(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)),
			spec("float", float.class, P, consts(0F, -1.5F, Float.NaN, Float.MAX_VALUE)),
			spec("double", double.class, P, consts(0D, -1e300, Double.NaN, Double.MIN_VALUE))
		));
		for(var prim : List.copyOf(types)){
			var wrapper = SupportedPrimitive.get((Class<?>)prim.type).orElseThrow().wrapper;
			types.add(new TypeSpec(wrapper.getSimpleName(), wrapper, prim.values, traits(BOXED, COMPARABLE), List.of()));
		}
		
		var C      = traits(COMPARABLE);
		var E      = traits(COMPARABLE, ENUM);
		var arr    = traits(ARRAY, NO_VALUE_EQ, NO_FIXED);
		var unsafe = traits(UNSAFE, NO_FIXED);
		var opt    = traits(OPTIONAL, PARAMETERIZED, NO_FIXED);
		var wide   = WIDE_ENUM.getEnumConstants();
		types.addAll(List.of(
			spec("String", String.class, traits(COMPARABLE, NO_FIXED), consts("", "hello", LONG_STR, UNICODE)),
			spec("Small enum", Small.class, E, consts(Small.A, Small.C)),
			spec("Wide enum", WIDE_ENUM, E, consts(wide[0], wide[150], wide[299])),
			spec("Duration", Duration.class, C, consts(Duration.ZERO, Duration.ofSeconds(-5, 123), Duration.ofDays(100_000))),
			spec("Instant", Instant.class, C, consts(Instant.EPOCH, Instant.ofEpochSecond(1_700_000_000L, 123_456_789), Instant.MAX)),
			spec("LocalDate", LocalDate.class, C, consts(LocalDate.EPOCH, LocalDate.MIN, LocalDate.MAX)),
			spec("LocalTime", LocalTime.class, C, consts(LocalTime.MIDNIGHT, LocalTime.of(12, 34, 56, 789), LocalTime.MAX)),
			spec("LocalDateTime", LocalDateTime.class, C, consts(LocalDateTime.of(2024, 2, 29, 23, 59, 59, 999_999_999), LocalDateTime.MIN, LocalDateTime.MAX)),
			
			spec("byte[]", byte[].class, arr, p -> new byte[0], p -> new byte[]{1, -2, 3}, p -> bytes(300)),
			spec("int[]", int[].class, arr, p -> new int[0], p -> new int[]{0, -1, Integer.MAX_VALUE}),
			spec("float[]", float[].class, arr, p -> new float[0], p -> new float[]{0, Float.NaN, -3.25F}),
			spec("boolean[]", boolean[].class, arr, p -> new boolean[0], p -> new boolean[]{true, false, true, true, false, false, false, true, true}),
			spec("Integer[]", Integer[].class, arr, p -> new Integer[0], p -> new Integer[]{1, -1, Integer.MAX_VALUE}),
			spec("String[]", String[].class, arr, p -> new String[0], p -> new String[]{"a", "", UNICODE}),
			spec("ByteBuffer", ByteBuffer.class, traits(NO_VALUE_EQ, NO_FIXED),
			     p -> ByteBuffer.allocate(0), p -> ByteBuffer.wrap(new byte[]{4, 5, 6}), p -> ByteBuffer.wrap(bytes(200))),
			spec("compressed byte[]", byte[].class, traits(ARRAY, NO_VALUE_EQ, NO_FIXED, FIELD_ONLY), List.of(rle()),
			     p -> new byte[0], p -> new byte[100], p -> bytes(300)),
			spec("compressed ByteBuffer", ByteBuffer.class, traits(NO_VALUE_EQ, NO_FIXED, FIELD_ONLY), List.of(rle()),
			     p -> ByteBuffer.allocate(0), p -> ByteBuffer.wrap(new byte[100]), p -> ByteBuffer.wrap(bytes(300))),
			
			spec("Class", Class.class, unsafe, List.of(Annotations.make(IOUnsafeValue.class)),
			     consts(String.class, int.class, Flat.class)),
			spec("Type", Type.class, unsafe, List.of(Annotations.make(IOUnsafeValue.class)),
			     consts(int.class, List.class, param(List.class, Integer.class), param(Map.class, String.class, Flat.class))),
			
			spec("Flat", Flat.class, traits(INSTANCE, REFERENCEABLE), consts(new Flat(), new Flat(-7, 1.5, true))),
			spec("RefInst", RefInst.class, traits(INSTANCE, REFERENCEABLE, NO_FIXED), p -> new RefInst(), p -> new RefInst(new Flat(3, -2, true))),
			spec("Nested", Nested.class, traits(INSTANCE, REFERENCEABLE), consts(new Nested(new Flat(), 0), new Nested(new Flat(1, 2, false), 1L<<40))),
			spec("Def", Point.class, traits(INSTANCE, REFERENCEABLE, NO_FIXED), consts(Point.of(0, ""), Point.of(-9, UNICODE))),
			spec("sealed interface", Shape.class, traits(INSTANCE, SEALED, NO_FIXED),
			     consts(new Shape.Circle(2.5F), new Shape.Square(4, "sq"))),
			spec("sealed class", SealedFixtures.Element.class, traits(INSTANCE, SEALED, NO_FIXED),
			     consts(new SealedFixtures.First(5), new SealedFixtures.Second(-1L<<50))),
			
			spec("Optional<String>", param(Optional.class, String.class), opt,
			     consts(Optional.empty(), Optional.of(""), Optional.of(UNICODE))),
			spec("Optional<Integer>", param(Optional.class, Integer.class), opt,
			     consts(Optional.empty(), Optional.of(-4))),
			spec("Optional<Instant>", param(Optional.class, Instant.class), opt,
			     consts(Optional.empty(), Optional.of(Instant.ofEpochSecond(99, 1)))),
			spec("Optional<Flat>", param(Optional.class, Flat.class), traits(OPTIONAL, PARAMETERIZED, NO_FIXED, REFERENCEABLE),
			     consts(Optional.empty(), Optional.of(new Flat(1, 1, true)))),
			
			spec("ContiguousIOList<Integer>", param(ContiguousIOList.class, Integer.class), traits(INSTANCE, UNMANAGED, PARAMETERIZED, REFERENCEABLE),
			     p -> intList(p, List.of()), p -> intList(p, List.of(1, -2, Integer.MAX_VALUE))),
			spec("HashIOMap<Integer, String>", param(HashIOMap.class, Integer.class, String.class), traits(INSTANCE, UNMANAGED, PARAMETERIZED, REFERENCEABLE),
			     p -> strMap(p, Map.of()), p -> strMap(p, Map.of(1, "a", -5, UNICODE)))
		));
		return types;
	}
	
	private static IOCompression rle(){ return Annotations.makeVal(IOCompression.class, IOCompression.Type.RLE); }
	
	private static byte[] bytes(int len){
		var b = new byte[len];
		for(int i = 0; i<len; i++) b[i] = (byte)(i*31 + i/7);
		return b;
	}
	private static ContiguousIOList<Integer> intList(DataProvider provider, List<Integer> values) throws IOException{
		var l = new ContiguousIOList<Integer>(provider, AllocateTicket.bytes(16).submit(provider), IOType.of(ContiguousIOList.class, Integer.class));
		l.addAll(values);
		return l;
	}
	private static HashIOMap<Integer, String> strMap(DataProvider provider, Map<Integer, String> values) throws IOException{
		var m = new HashIOMap<Integer, String>(provider, AllocateTicket.bytes(16).submit(provider), IOType.of(HashIOMap.class, Integer.class, String.class));
		m.putAll(values);
		return m;
	}
	
	record Rule(String name, String why, BiPredicate<TypeSpec, Mode> invalid){ }
	
	private static final Set<Mode>     KEY_MODES      = EnumSet.of(MAP_KEY, HASH_SET, TREE_SET);
	private static final Set<Mode>     FIELD_MODES    = EnumSet.of(PLAIN, NULLABLE_FIELD, ARRAY_FIELD, LIST_FIELD, OPTIONAL_FIELD, FIXED_VARYING, REFERENCE);
	private static final Set<Mode>     TYPE_ARG_MODES = EnumSet.of(GENERIC, ROOT, LIST_FIELD, OPTIONAL_FIELD, LINKED_LIST, MAP_KEY, MAP_VALUE, HASH_SET, TREE_SET);
	private static final Set<Class<?>> PRIM_ARRAYS    = Set.of(byte.class, int.class, float.class, boolean.class);
	
	private static boolean isIOInstanceClass(TypeSpec t){
		return t.type instanceof Class<?> c && IOInstance.isInstance(c);
	}
	
	/// Combinations that are invalid by design. A case matching any rule is not generated
	private static final List<Rule> VALIDITY_RULES = List.of(
		new Rule("nullablePrimitive", "a primitive has no null",
		         (t, m) -> m == NULLABLE_FIELD && t.is(PRIMITIVE)),
		new Rule("primitiveIsBoxed", "a type argument or Object slot holds the boxed form, the boxed case covers it",
		         (t, m) -> t.is(PRIMITIVE) && TYPE_ARG_MODES.contains(m)),
		new Rule("referenceNeedsInstance", "FieldRegistry only accepts @Reference on concrete IOInstance types",
		         (t, m) -> m == REFERENCE && !t.is(REFERENCEABLE)),
		new Rule("primitiveArrayWrappers", "only byte[], int[], float[] and boolean[] have array fields (see GeneralTypeHandlingTests.wrapperListing)",
		         (t, m) -> m == ARRAY_FIELD && t.is(PRIMITIVE) && !PRIM_ARRAYS.contains((Class<?>)t.type)),
		new Rule("typedCollectionElement", "T[] and List<T> fields exist for IOInstance, enum, String and Integer elements, others need @IOValue.Generic",
		         (t, m) -> (m == ARRAY_FIELD || m == LIST_FIELD) && !t.is(PRIMITIVE) &&
		                   !(t.is(INSTANCE) && !t.is(UNMANAGED) || t.is(ENUM) || t.type == String.class || t.type == Integer.class)),
		new Rule("noGenericArray", "Java has no arrays of parameterized types",
		         (t, m) -> m == ARRAY_FIELD && t.is(PARAMETERIZED)),
		new Rule("optionalIsFieldOnly", "Optional is a field shape, not a value: it can not be nested, nullable or stored on its own",
		         (t, m) -> t.is(OPTIONAL) && m != PLAIN && m != REFERENCE && m != FIXED_VARYING),
		new Rule("unsafeNeedsTypedField", "Class and Type are only stored by a field of their own type marked @IOUnsafeValue",
		         (t, m) -> t.is(UNSAFE) && !FIELD_MODES.contains(m)),
		new Rule("fieldOnlyAnnotation", "the annotation that defines the type only exists on a field",
		         (t, m) -> t.is(FIELD_ONLY) && m != PLAIN && m != NULLABLE_FIELD),
		new Rule("contiguousListElement", "ContiguousIOList elements are primitives, String or IOInstances (its TYPE_CHECK)",
		         (t, m) -> m == CONTIGUOUS_LIST && !(t.is(PRIMITIVE) || t.is(BOXED) || t.type == String.class || t.is(INSTANCE))),
		new Rule("linkedListElement", "LinkedIOList elements are primitives or managed IOInstances (its LIST_TYPE_CHECK)",
		         (t, m) -> m == LINKED_LIST && !(t.is(BOXED) || isIOInstanceClass(t) && !t.is(UNMANAGED))),
		new Rule("treeSetNeedsComparable", "IOTreeSet orders by compareTo",
		         (t, m) -> m == TREE_SET && !t.is(COMPARABLE)),
		new Rule("noValueEqualityKey", "arrays compare by identity and ByteBuffer by its mutable position, so neither can be looked up",
		         (t, m) -> KEY_MODES.contains(m) && t.is(NO_VALUE_EQ)),
		new Rule("unmanagedKey", "an unmanaged value is a live mutable structure, not a key",
		         (t, m) -> KEY_MODES.contains(m) && t.is(UNMANAGED)),
		new Rule("fixedNeedsFixedFields", "a fixed layout needs every field to have a fixed size form",
		         (t, m) -> m == FIXED_VARYING && t.is(NO_FIXED))
	);
	
	/// Valid combinations that fail because of a library bug. They must keep failing until the bug is fixed.
	private static final Map<String, String> KNOWN_FAILURES = knownFailures();
	
	private static String n(String type, Mode mode){ return type + " × " + mode.label; }
	private static String[] n(Mode mode, String... types){
		return Arrays.stream(types).map(t -> n(t, mode)).toArray(String[]::new);
	}
	
	private static Map<String, String> knownFailures(){
		var res = new LinkedHashMap<String, String>();
		KnownGroup known = (desc, names) -> {
			for(var name : Arrays.stream(names).flatMap(o -> o instanceof String[] a? Arrays.stream(a) : Stream.of((String)o)).toList()){
				if(res.put(name, desc) != null) throw new IllegalStateException("Duplicate known failure " + name);
			}
		};
		
		known.add("IOTypeDB.PersistentDB can not record a root whose holder has a sealed interface field: 'Invalid stored class'",
		          n("sealed interface", PLAIN), n("sealed interface", NULLABLE_FIELD), n("sealed interface", LIST_FIELD), n("sealed interface", OPTIONAL_FIELD));
		known.add("@IOCompression on a nullable field can not store null: ByteBuffer write fails 'Generator(s) have not been satisfied', byte[] fails the struct integrity check",
		          n(NULLABLE_FIELD, "compressed ByteBuffer", "compressed byte[]"));
		known.add("HashIOMap.checkValue (DEBUG_VALIDATION) writes the value to a throwaway provider that can not allocate, so a value with a new @Reference can not be a root or map value",
		          n(REFERENCE, "Flat", "Nested", "Optional<Flat>"),
		          n("RefInst", PLAIN), n("RefInst", NULLABLE_FIELD), n("RefInst", GENERIC), n("RefInst", OPTIONAL_FIELD), n("RefInst", ROOT), n("RefInst", MAP_VALUE));
		known.add("a value with a new @Reference can not be measured before it is written (RefField.ReferenceCompanion.newReferenceWhileMeasuring TODO)",
		          n(ARRAY_FIELD, "RefInst"), n("RefInst", LIST_FIELD), n("RefInst", REFERENCE), n("RefInst", CONTIGUOUS_LIST),
		          n("RefInst", LINKED_LIST), n("RefInst", MAP_KEY), n("RefInst", HASH_SET));
		known.add("IOTreeSet.validate (DEBUG_VALIDATION) expects compareTo to return exactly -1 or 1, these types return other magnitudes",
		          n(TREE_SET, "Byte", "Short", "Character", "String", "Small enum", "Wide enum", "LocalDate", "LocalDateTime"));
		known.add("ValueStorage.Primitive.write has no CHAR case, so char list elements are never written",
		          n(CONTIGUOUS_LIST, "char", "Character"), n("Character", LINKED_LIST));
		known.add("ValueStorage.makeStorage has no storage for enums, object arrays or ByteBuffer ('is not an IOInstance'), the generic field stores them",
		          n(ROOT, "Small enum", "Wide enum", "Integer[]", "String[]", "ByteBuffer"),
		          n(MAP_VALUE, "Small enum", "Wide enum", "Integer[]", "String[]", "ByteBuffer"));
		known.add("the generic field (DynamicSupport) has no ByteBuffer support: NotImplementedException",
		          n(GENERIC, "ByteBuffer"));
		known.add("IOFieldPrimitive FDouble/FFloat instancesEqual uses ==, so a holder with NaN is not equal to its copy (IONode.checkSetValue)",
		          n(PLAIN, "double", "float"));
		known.add("IOFieldOptional compares with Optional.equals, so an Optional of an array is never equal to its copy (IONode.checkSetValue)",
		          n(OPTIONAL_FIELD, "byte[]", "int[]", "float[]", "boolean[]", "Integer[]", "String[]"));
		known.add("Optional<ByteBuffer>: the inner IOFieldByteBuffer gets HAS_GENERATED_NAME, IOField.legacyFlagCheck throws ShouldNeverHappenError",
		          n(OPTIONAL_FIELD, "ByteBuffer"));
		known.add("Optional<Class/Type> with @IOUnsafeValue: IOFieldOptional is not marked unsafe, compile throws ShouldNeverHappenError",
		          n(OPTIONAL_FIELD, "Class", "Type"));
		known.add("an unmanaged value inside an Optional field is not walked, scanGarbage reports its chunks as unknown free chunks",
		          n(OPTIONAL_FIELD, "ContiguousIOList<Integer>", "HashIOMap<Integer, String>"));
		known.add("a non null @Reference to an immutable Def does not compile: the integrity check allocates a default through " +
		          "IOFieldObjectReference.newDefault, the Def impl has no empty constructor",
		          n(REFERENCE, "Def"));
		known.add("ValueStorage.FixedReferenceSealedInstance element field lacks the DYNAMIC type flag, walking the list (scanGarbage) fails IOField.legacyFlagCheck",
		          n(CONTIGUOUS_LIST, "sealed class", "sealed interface"));
		known.add("an array of a sealed interface has no field implementation (List of it does)",
		          n(ARRAY_FIELD, "sealed interface"));
		known.add("boxed Byte/Float/Double ignore their VaryingSize: FByteBoxed always writes 1 byte, FFloatBoxed/FDoubleBoxed write with VOID and " +
		          "drop the value without TooSmall (also in ContiguousIOList elements)",
		          n(FIXED_VARYING, "Byte", "Float", "Double"));
		known.add("LocalDate/LocalTime/LocalDateTime with a small VaryingSize: LocalDate drops the value, LocalTime/LocalDateTime throw OutOfBitDepth instead of VaryingSize.TooSmall",
		          n(FIXED_VARYING, "LocalDate", "LocalTime", "LocalDateTime"));
		return res;
	}
	
	private interface KnownGroup{
		/// @param names case names or arrays of them
		void add(String desc, Object... names);
	}
	
	private static List<Case> allCases(){
		var res = new ArrayList<Case>();
		for(var t : types()){
			for(var m : Mode.values()){
				if(VALIDITY_RULES.stream().anyMatch(r -> r.invalid.test(t, m))) continue;
				res.add(new Case(t, m));
			}
		}
		return res;
	}
	
	@org.testng.annotations.DataProvider(parallel = true)
	Object[][] cases(){
		return allCases().stream().map(c -> new Object[]{c}).toArray(Object[][]::new);
	}
	
	@Test
	void knownFailuresAreCases(){
		var names = allCases().stream().map(Case::name).collect(Collectors.toSet());
		assertThat(names).as("KNOWN_FAILURES entries that are not a generated case").containsAll(KNOWN_FAILURES.keySet());
	}
	
	@Test
	void everyRuleExcludesSomething(){
		var types = types();
		for(var rule : VALIDITY_RULES){
			var used = types.stream().anyMatch(t -> Arrays.stream(Mode.values()).anyMatch(m -> rule.invalid.test(t, m)));
			assertThat(used).as("Rule " + rule.name + " excludes nothing").isTrue();
		}
	}
	
	@Test(dataProvider = "cases")
	void coverage(Case c) throws Throwable{
		var known = KNOWN_FAILURES.get(c.name());
		
		Throwable err = null;
		try{
			run(c);
		}catch(Throwable e){
			err = e;
		}
		
		if(known == null){
			if(err != null) throw new AssertionError("Case '" + c + "' failed", err);
			return;
		}
		if(err == null){
			throw new AssertionError("Known failure '" + c + "' now works: remove it from KNOWN_FAILURES (" + known + ")");
		}
	}
	
	private static void run(Case c) throws Throwable{
		if(c.mode.holder){
			runHolder(c);
		}else{
			runCollection(c);
		}
	}
	
	private static final Map<String, Class<?>> HOLDERS = new ConcurrentHashMap<>();
	private static final AtomicInteger         IDS     = new AtomicInteger();
	
	// Defined in the test's own loader: a reopened type DB then loads the holder by name instead of making a template.
	private static Class<?> holderClass(Case c){
		return HOLDERS.computeIfAbsent(c.name(), n -> {
			var t = c.type;
			var m = c.mode;
			
			var ann = new ArrayList<Annotation>();
			ann.add(Annotations.make(IOValue.class));
			ann.addAll(t.fieldAnnotations);
			
			var type = switch(m){
				case PLAIN, NULLABLE_FIELD, REFERENCE, FIXED_VARYING -> t.type;
				case GENERIC -> Object.class;
				case ARRAY_FIELD -> ((Class<?>)t.type).arrayType();
				case LIST_FIELD -> param(List.class, t.boxed());
				case OPTIONAL_FIELD -> param(Optional.class, t.boxed());
				default -> throw new IllegalStateException(m + " has no holder");
			};
			switch(m){
				case NULLABLE_FIELD -> ann.add(Annotations.makeNullability(NULLABLE));
				case GENERIC -> ann.add(Annotations.make(IOValue.Generic.class));
				case REFERENCE -> ann.add(Annotations.make(IOValue.Reference.class));
				default -> { }
			}
			
			var name = TypeCoverageTests.class.getPackageName() + ".TypeCoverageHolder" + IDS.incrementAndGet();
			return TempClassGen.genIn(LOOKUP, new TempClassGen.ClassGen(
				name,
				List.of(new TempClassGen.FieldGen("val", Visibility.PUBLIC, false, type, ann, null)),
				Set.of(new TempClassGen.CtorType.Empty()),
				IOInstance.Managed.class,
				List.of(),
				List.of()
			));
		});
	}
	
	private static List<Object> holderValues(Case c, DataProvider provider) throws IOException{
		var values = c.type.make(provider);
		return switch(c.mode){
			case PLAIN, GENERIC, REFERENCE, FIXED_VARYING -> values;
			case NULLABLE_FIELD -> {
				var res = new ArrayList<>(values);
				res.add(null);
				yield res;
			}
			case ARRAY_FIELD -> {
				var comp = (Class<?>)c.type.type;
				var full = Array.newInstance(comp, values.size());
				for(int i = 0; i<values.size(); i++) Array.set(full, i, values.get(i));
				yield List.of(Array.newInstance(comp, 0), full);
			}
			case LIST_FIELD -> List.of(List.of(), new ArrayList<>(values));
			case OPTIONAL_FIELD -> {
				var res = new ArrayList<Object>();
				res.add(Optional.empty());
				for(var v : values) res.add(Optional.of(v));
				yield res;
			}
			default -> throw new IllegalStateException();
		};
	}
	
	private static <T extends IOInstance<T>> T makeHolder(Struct<T> struct, Object value) throws ReflectiveOperationException{
		var inst = struct.make();
		valField(struct).set(inst, value);
		return inst;
	}
	private static Field valField(Struct<?> struct) throws NoSuchFieldException{
		return struct.getType().getField("val");
	}
	
	@SuppressWarnings("unchecked")
	private static <T extends IOInstance<T>> void runHolder(Case c) throws Throwable{
		var struct = (Struct<T>)Struct.of((Class<T>)holderClass(c), STATE_DONE);
		var field  = valField(struct);
		
		var scratch = Cluster.emptyMem();
		if(c.mode == FIXED_VARYING){
			for(var v : holderValues(c, scratch)){
				fixedVaryingRoundTrip(c, scratch, struct, makeHolder(struct, v));
			}
			return;
		}
		
		var pipe = StandardStructPipe.of(struct, STATE_DONE);
		
		for(var v : holderValues(c, scratch)){
			var inst  = makeHolder(struct, v);
			var chunk = AllocateTicket.bytes(64).submit(scratch);
			
			long written;
			try(var io = chunk.io()){
				pipe.write(scratch, io, inst);
				written = io.getPos();
			}
			
			var measured = pipe.calcUnknownSize(scratch, inst, WordSpace.BYTE);
			assertThat(measured).as("measured size of " + str(v)).isEqualTo(written);
			
			var read = pipe.readNew(scratch, chunk, null);
			assertEq(field.get(read), v, "pipe round trip");
		}
		
		var cluster  = Cluster.emptyMem();
		var expected = holderValues(c, cluster);
		for(int i = 0; i<expected.size(); i++){
			cluster.roots().provide("v" + i, makeHolder(struct, expected.get(i)));
		}
		
		UnsafeCheck verify = cl -> {
			for(int i = 0; i<expected.size(); i++){
				var read = cl.roots().require("v" + i, struct.getType());
				assertEq(field.get(read), expected.get(i), "root holder " + i);
			}
		};
		verifyPersisted(cluster, verify);
	}
	
	private interface UnsafeCheck{
		void check(Cluster cluster) throws Throwable;
	}
	
	private static void verifyPersisted(Cluster cluster, UnsafeCheck verify) throws Throwable{
		verify.check(cluster);
		cluster.scanGarbage(ERROR);
		
		Cluster reopened;
		try{
			reopened = TestUtils.reopenMem(cluster);
		}catch(Throwable e){
			throw new AssertionError("Failed to reopen", e);
		}
		try{
			verify.check(reopened);
		}catch(Throwable e){
			throw new AssertionError("Failed after reopen", e);
		}
	}
	
	private static <T extends IOInstance<T>> void fixedVaryingRoundTrip(Case c, Cluster provider, Struct<T> struct, T inst) throws Throwable{
		var                    rec   = VaryingSize.Provider.record((max, ptr, id) -> NumberSize.VOID);
		BaseFixedStructPipe<T> pipe  = FixedVaryingStructPipe.tryVarying(struct, rec);
		var                    sizes = new ArrayList<>(rec.export());
		
		for(int attempt = 0; ; attempt++){
			var chunk = AllocateTicket.bytes(64).submit(provider);
			
			long written;
			try(var io = chunk.io()){
				pipe.write(provider, io, inst);
				written = io.getPos();
			}catch(VaryingSize.TooSmall e){
				if(attempt>8) throw e;
				e.tooSmallIdMap.forEach((v, s) -> sizes.set(v.id, s));
				pipe = FixedVaryingStructPipe.tryVarying(struct, VaryingSize.Provider.repeat(List.copyOf(sizes)));
				continue;
			}
			
			if(c.type.is(INSTANCE)){
				assertThat(pipe).as("pipe of an inline instance holder").isInstanceOf(FixedVaryingStructPipe.class);
			}
			
			assertThat(written).as("written size").isEqualTo(pipe.getFixedDescriptor().get(WordSpace.BYTE));
			var full = FixedStructPipe.of(struct, STATE_DONE).getFixedDescriptor().get(WordSpace.BYTE);
			assertThat(written).as("varying size must not exceed full fixed size").isLessThanOrEqualTo(full);
			
			var read = pipe.readNew(provider, chunk, null);
			assertEq(valField(struct).get(read), valField(struct).get(inst), "FixedVaryingStructPipe round trip");
			return;
		}
	}
	
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void runCollection(Case c) throws Throwable{
		var t       = c.type;
		var cluster = Cluster.emptyMem();
		var values  = t.make(cluster);
		
		UnsafeCheck verify = switch(c.mode){
			case ROOT -> {
				for(int i = 0; i<values.size(); i++){
					cluster.roots().provide("v" + i, values.get(i));
				}
				
				yield cl -> {
					for(int i = 0; i<values.size(); i++){
						assertEq(cl.roots().require("v" + i, Object.class), values.get(i), "root " + i);
					}
				};
			}
			case CONTIGUOUS_LIST, LINKED_LIST -> {
				var raw = c.mode == CONTIGUOUS_LIST? ContiguousIOList.class : LinkedIOList.class;
				
				IOList list = cluster.roots().request("list", raw, t.type);
				list.addAll(values);
				
				if(list instanceof ContiguousIOList<?> cl){
					checkElementStorage(c, cl);
				}
				
				yield cl -> {
					IOList read = cl.roots().request("list", raw, t.type);
					assertThat(read.size()).as("list size").isEqualTo(values.size());
					for(int i = 0; i<values.size(); i++){
						assertEq(read.get(i), values.get(i), "list element " + i);
					}
				};
			}
			case MAP_KEY, MAP_VALUE -> {
				boolean key = c.mode == MAP_KEY;
				IOMap map = key?
				            cluster.roots().request("map", HashIOMap.class, t.boxed(), Integer.class) :
				            cluster.roots().request("map", HashIOMap.class, Integer.class, t.boxed());
				
				for(int i = 0; i<values.size(); i++){
					if(key) map.put(values.get(i), i);
					else map.put(i, values.get(i));
				}
				
				yield cl -> {
					IOMap read = key?
					             cl.roots().request("map", HashIOMap.class, t.boxed(), Integer.class) :
					             cl.roots().request("map", HashIOMap.class, Integer.class, t.boxed());
					
					assertThat(read.size()).as("map size").isEqualTo(values.size());
					
					for(int i = 0; i<values.size(); i++){
						if(key) assertThat(read.get(values.get(i))).as("value of key " + str(values.get(i))).isEqualTo(i);
						else assertEq(read.get(i), values.get(i), "map value " + i);
					}
				};
			}
			case HASH_SET, TREE_SET -> {
				var   raw = c.mode == HASH_SET? IOHashSet.class : IOTreeSet.class;
				IOSet set = cluster.roots().request("set", raw, t.boxed());
				
				for(var v : values){
					assertThat(set.add(v)).as("add " + str(v)).isTrue();
				}
				
				yield cl -> {
					IOSet read = cl.roots().request("set", raw, t.boxed());
					assertThat(read.size()).as("set size").isEqualTo(values.size());
					for(var v : values){
						assertThat(read.contains(v)).as("contains " + str(v)).isTrue();
					}
					
					var all  = new ArrayList<>();
					var iter = read.iterator();
					while(iter.hasNext()) all.add(iter.ioNext());
					assertThat(all).as("iterated elements").containsExactlyInAnyOrderElementsOf(values);
				};
			}
			default -> throw new IllegalStateException();
		};
		verifyPersisted(cluster, verify);
	}
	
	private static void checkElementStorage(Case c, ContiguousIOList<?> list) throws ReflectiveOperationException{
		if(!c.type.is(INSTANCE) || c.type.is(SEALED) || c.type.is(UNMANAGED)) return;
		
		// The chosen element layout is private
		var f = ContiguousIOList.class.getDeclaredField("storage");
		f.setAccessible(true);
		var storage = f.get(list);
		
		if(c.type.is(NO_FIXED)){
			assertThat(storage).as("element storage").isInstanceOf(ValueStorage.FixedReferenceInstance.class);
			return;
		}
		
		assertThat(storage).as("element storage").isInstanceOf(ValueStorage.FixedInstance.class);
		var pipe = ((ValueStorage.FixedInstance<?>)storage).getPipe();
		assertThat(pipe).as("element pipe").isInstanceOf(FixedVaryingStructPipe.class);
	}
	
	private static void assertEq(Object actual, Object expected, String what){
		if(!deepEq(actual, expected)){
			throw new AssertionError(what + ": expected " + str(expected) + " but got " + str(actual));
		}
	}
	
	private static boolean deepEq(Object a, Object b){
		if(a == b) return true;
		if(a == null || b == null) return false;
		if(a.getClass().isArray() && b.getClass().isArray()){
			int len = Array.getLength(a);
			if(len != Array.getLength(b)) return false;
			for(int i = 0; i<len; i++){
				if(!deepEq(Array.get(a, i), Array.get(b, i))) return false;
			}
			return true;
		}
		if(a instanceof List<?> la && b instanceof List<?> lb){
			if(la.size() != lb.size()) return false;
			for(int i = 0; i<la.size(); i++){
				if(!deepEq(la.get(i), lb.get(i))) return false;
			}
			return true;
		}
		if(a instanceof Optional<?> oa && b instanceof Optional<?> ob){
			return oa.isPresent() == ob.isPresent() && (oa.isEmpty() || deepEq(oa.get(), ob.get()));
		}
		return Objects.equals(a, b);
	}
	
	private static String str(Object o){
		if(o == null) return "null";
		
		if(o.getClass().isArray()){
			var len = Array.getLength(o);
			return o.getClass().getComponentType().getSimpleName() + "[" + len + "]" +
			       IntStream.range(0, Math.min(len, 8))
			                .mapToObj(i -> str(Array.get(o, i)))
			                .collect(Collectors.joining(", ", "{", len>8? ", ...}" : "}"));
		}
		
		var s = o.toString();
		return s.length()>200? s.substring(0, 200) + "..." : s;
	}
}
