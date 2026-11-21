package com.lapissea.dfs.inspect.logging;

import com.google.gson.Gson;
import com.lapissea.dfs.config.ConfigUtils;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.logging.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public record MemoryLogConfig(int negotiationPort, LoggerType loggerType, LoggerType loggerFallbackType, boolean threadedOutput){
	public enum LoggerType{NONE, LOCAL, SERVER}
	
	private static MemoryLogConfig config;
	
	/// Reads {@code config.json} from the working directory once, defaults when it is missing or invalid.
	public static synchronized MemoryLogConfig read(){
		if(config != null) return config;
		var path = Path.of("config.json");
		if(!Files.exists(path)) return config = new MemoryLogConfig(Map.of());
		try(var reader = Files.newBufferedReader(path)){
			Map<String, Object> values = new Gson().fromJson(reader, Map.class);
			return config = new MemoryLogConfig(values == null? Map.of() : values);
		}catch(IOException|RuntimeException e){
			Log.warn("Unable to load logging config: {}", e);
			return config = new MemoryLogConfig(Map.of());
		}
	}
	
	public MemoryLogConfig(Map<String, Object> data){
		this(ConfigUtils.configInt("port", data, IPC.DEFAULT_PORT),
		     ConfigUtils.configEnum("loggerType", data, LoggerType.NONE),
		     ConfigUtils.configEnum("loggerFallback", data, LoggerType.NONE),
		     ConfigUtils.configBoolean("threadedOutput", data, false));
	}
	public MemoryLogConfig{
		if(negotiationPort<1 || negotiationPort>65535) throw new IllegalArgumentException("Invalid logging port: " + negotiationPort);
	}
}
