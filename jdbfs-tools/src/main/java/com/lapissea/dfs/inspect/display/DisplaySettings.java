package com.lapissea.dfs.inspect.display;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.lapissea.dfs.logging.Log;
import imgui.type.ImBoolean;
import imgui.type.ImInt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class DisplaySettings{
	
	private interface Binding{
		Object get();
		void set(Object value);
	}
	
	private static final Gson GSON          = new GsonBuilder().setPrettyPrinting().create();
	private static final long SAVE_INTERVAL = 500_000_000L;
	
	private final Path                 path;
	private final Map<String, Object>  loaded;
	private final Map<String, Binding> bindings = new LinkedHashMap<>();
	private       String               lastSaved;
	private       long                 lastCheck;
	
	public DisplaySettings(Path path){
		this.path = Objects.requireNonNull(path);
		loaded = read(path);
		lastSaved = loaded.isEmpty()? null : GSON.toJson(new TreeMap<>(loaded));
	}
	
	private static Map<String, Object> read(Path path){
		if(!Files.exists(path)) return Map.of();
		try(var reader = Files.newBufferedReader(path)){
			Map<String, Object> values = GSON.fromJson(reader, new TypeToken<Map<String, Object>>(){ }.getType());
			return values == null? Map.of() : values;
		}catch(IOException|RuntimeException e){
			Log.warn("Unable to load display settings from {}: {}", path, e);
			return Map.of();
		}
	}
	
	private void bind(String key, Binding binding){
		if(bindings.putIfAbsent(key, binding) != null) throw new IllegalStateException("Duplicate setting " + key);
		var value = loaded.get(key);
		if(value == null) return;
		try{
			binding.set(value);
		}catch(RuntimeException e){
			Log.warn("Ignoring display setting {} = {}: {}", key, value, e);
		}
	}
	
	public void bind(String key, ImBoolean value){
		bind(key, new Binding(){
			@Override
			public Object get(){ return value.get(); }
			@Override
			public void set(Object v){ value.set((Boolean)v); }
		});
	}
	public void bind(String key, ImInt value){
		bind(key, new Binding(){
			@Override
			public Object get(){ return value.get(); }
			@Override
			public void set(Object v){ value.set(((Number)v).intValue()); }
		});
	}
	public void bind(String key, int[] value){
		bind(key, new Binding(){
			@Override
			public Object get(){ return value[0]; }
			@Override
			public void set(Object v){ value[0] = ((Number)v).intValue(); }
		});
	}
	public void bind(String key, float[] value){
		bind(key, new Binding(){
			@Override
			public Object get(){ return value[0]; }
			@Override
			public void set(Object v){ value[0] = ((Number)v).floatValue(); }
		});
	}
	
	public void tick(){
		long now = System.nanoTime();
		if(now - lastCheck<SAVE_INTERVAL) return;
		lastCheck = now;
		save();
	}
	
	public void save(){
		var values = new TreeMap<>(loaded);
		bindings.forEach((key, binding) -> values.put(key, binding.get()));
		var json = GSON.toJson(values);
		if(json.equals(lastSaved)) return;
		try{
			var tmp = path.resolveSibling(path.getFileName() + ".tmp");
			Files.writeString(tmp, json);
			Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			lastSaved = json;
		}catch(IOException e){
			Log.warn("Unable to save display settings on {}: {}", path, e);
			lastSaved = json;
		}
	}
}
