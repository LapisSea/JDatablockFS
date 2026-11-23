package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.display.VulkanDisplay;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.inspect.logging.MemoryLogConfig;
import com.lapissea.dfs.io.impl.FileRandomAccessData;
import com.lapissea.util.LogUtil;
import com.sun.management.HotSpotDiagnosticMXBean;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

public final class LogServerStart{
	
	private static void returnIdleMemory(){
		try{
			ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).setVMOption("G1PeriodicGCInterval", "15000");
		}catch(RuntimeException e){
			LogUtil.printlnEr("Could not enable periodic GC: " + e);
		}
	}
	
	static{
		VulkanCore.prepareFormatting();
		//Eager init to reduce startup time
		Thread.ofVirtual().start(VulkanCore::preload);
//		LogUtil.Init.attach(LogUtil.Init.USE_CALL_THREAD|LogUtil.Init.USE_CALL_POS|LogUtil.Init.USE_TABULATED_HEADER);
	}
	
	public static void main(String[] args) throws InterruptedException{
		returnIdleMemory();
		
		var ingestServer = CompletableFuture.supplyAsync(() -> {
			return new DBLogIngestServer(() -> {
				var path = Files.createTempFile("jdbfs-server-capture-", ".db");
				path.toFile().deleteOnExit();
				
				var dbFile = new FileRandomAccessData(path.toFile());
				LogUtil.println(path);
				
				return new FrameDB(dbFile);
			}, MemoryLogConfig.read().negotiationPort());
		});
		
		LogUtil.println("loaded");
		
		var ingestProcess = ingestServer.thenAcceptAsync(server -> {
			if(!Arrays.asList(args).contains("nodata") && System.getProperty("initialData") == null && Arrays.stream(args).noneMatch(a -> a.startsWith("--watch=")))
				Thread.ofPlatform().name("dummy-mapAdd").start(() -> {
					try{
						LogServerDummyData.mapAdd();
					}catch(Throwable e){
						new RuntimeException("Failed to send dummy data", e).printStackTrace();
						System.exit(1);
					}
				});
			try{
				server.start();
			}catch(Throwable e){
				e.printStackTrace();
				System.exit(1);
			}
		}, Thread.ofPlatform().name("Ingest")::start);
		
		var t = System.currentTimeMillis();
		var watched = Arrays.stream(args)
		                    .filter(a -> a.startsWith("--watch="))
		                    .map(a -> a.substring("--watch=".length()))
		                    .findFirst()
		                    .orElse(System.getProperty("initialData"));
		
		try(var fileWatch = watched == null? null : new FileWatch(Path.of(watched)); var display = new VulkanDisplay()){
			LogUtil.println("Initialized window in ", System.currentTimeMillis() - t, "ms");
			
			ingestServer.thenAccept(e -> {
				display.setSessionSetView(fileWatch == null? e.view : new SessionSetView.Combined(fileWatch.view(), e.view));
			});
			
			display.run();
		}catch(Throwable e){
			e.printStackTrace();
		}
		
		ingestProcess.whenComplete((server, e) -> System.exit(0));
		ingestServer.join().stop();
	}
}
