package com.lapissea.dfs.run;

import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.field.annotations.IOCompression;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.fuzz.FuzzingRunner;
import com.lapissea.fuzz.FuzzingStateEnv;
import com.lapissea.jorth.ClassDefinition;
import com.lapissea.jorth.exceptions.MalformedJorth;
import com.lapissea.jorth.lang.ClassName;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.Map;

import static com.lapissea.dfs.run.TestUtils.distributedRandomBatch;
import static org.assertj.core.api.Assertions.assertThat;

public class CompressionTests{
	
	@DataProvider(name = "comps")
	Object[][] comps(){
		return Arrays.stream(IOCompression.Type.values()).map(t -> new Object[]{t}).toArray(Object[][]::new);
	}
	
	@Test(dataProvider = "comps")
	void directIntegrity(IOCompression.Type type) throws IOException{
		var run = new byte[10];
		Arrays.fill(run, (byte)1);
		for(byte[] raw : new byte[][]{new byte[0], {42}, run}){
			assertThat(type.unpack(type.pack(raw))).as("%s round trip of %d bytes", type, raw.length).containsExactly(raw);
		}
		
		distributedRandomBatch(500, (r, iter) -> {
			try{
				byte[] raw = new byte[r.nextInt(1000)];
				for(int i = 0; i<raw.length; ){
					if(r.nextFloat()<0.2){
						for(int to = Math.min(i + r.nextInt(300) + 1, raw.length); i<to; i++){
							raw[i] = (byte)r.nextInt(256);
						}
					}else{
						var b = (byte)r.nextInt(256);
						for(int to = Math.min(i + r.nextInt(200) + 1, raw.length); i<to; i++){
							raw[i] = b;
						}
					}
				}
				
				byte[] compressed   = type.pack(raw);
				byte[] uncompressed = type.unpack(compressed);
				
				assertThat(uncompressed).as(() -> "Equality on iteration " + iter).containsExactly(raw);
			}catch(AssertionError e){
				throw e;
			}catch(Throwable e){
				throw new RuntimeException(iter + "", e);
			}
		});
	}
	
	
	@Test(dataProvider = "comps")
	void typeIntegrity(IOCompression.Type type){
		var fuz = FuzzingRunner.distributed(() -> {
			try{
				return createTypeIntegrityRunner(type);
			}catch(MalformedJorth e){
				throw new RuntimeException(e);
			}
		});
		fuz.runAndAssert(69, 500, 50);
	}
	
	private static <T extends IOInstance<T>> FuzzingRunner<?, ?, ?> createTypeIntegrityRunner(IOCompression.Type type) throws MalformedJorth{
		
		var name = CompressionTests.class.getPackageName() + ".Holder$" + type;
		var cw   = new ClassDefinition(null).finalAcc();
		cw.extendsType(IOInstance.Managed.class)
		  .name(ClassName.dotted(name));
		cw.field(byte[].class, "data")
		  .annotation(IOCompression.class, Map.of("value", type))
		  .annotation(IOValue.class);
		var bytecode = cw.getClassFile();
		
		//noinspection unchecked
		var clazz = (Class<T>)compressionHolder(name, bytecode);
		
		var struct = Struct.of(clazz);
		var pipe   = StandardStructPipe.of(struct);
		
		return new FuzzingRunner<>(FuzzingStateEnv.JustRandom.of(
			(rand, actionIndex, mark) -> {
				var instance = struct.emptyConstructor().make();
				
				var bytes = new byte[rand.nextInt(100)];
				rand.nextBytes(bytes);
				
				struct.getFields().requireExact(byte[].class, "data")
				      .set(null, instance, bytes);
				
				TestUtils.checkPipeInOutEquality(pipe, instance);
			}
		), FuzzingRunner::noopAction);
		
	}
	
	private static synchronized Class<?> compressionHolder(String name, byte[] bytecode){
		var lookup = MethodHandles.lookup();
		try{
			return Class.forName(name, false, lookup.lookupClass().getClassLoader());
		}catch(ClassNotFoundException ignored){
			try{
				return lookup.defineClass(bytecode);
			}catch(IllegalAccessException e){
				throw new IllegalStateException("Unable to define compression holder " + name, e);
			}
		}
	}
}
