package com.lapissea.dfs.inspect.logging;

import com.lapissea.dfs.inspect.LocalLogConnection;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.VulkanDisplay;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class LocalDisplayHost{
	private static final ExecutorService OWNER = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("Local database display").factory());
	private static       Host            current;
	
	private static final class Host{
		final ArrayList<LocalLogConnection>    captures = new ArrayList<>();
		final CompletableFuture<VulkanDisplay> ready    = new CompletableFuture<>();
		final CompletableFuture<Void>          stopped  = new CompletableFuture<>();
		boolean closing;
		
		void run(){
			try(var display = new VulkanDisplay()){
				synchronized(LocalDisplayHost.class){
					update(display);
					ready.complete(display);
				}
				display.run();
			}catch(Throwable e){
				ready.completeExceptionally(e);
				e.printStackTrace();
			}finally{
				ArrayList<LocalLogConnection> closingCaptures;
				synchronized(LocalDisplayHost.class){
					closing = true;
					closingCaptures = new ArrayList<>(captures);
					if(current == this) current = null;
				}
				for(var capture : closingCaptures){
					try{
						capture.close();
					}catch(IOException e){
						e.printStackTrace();
					}
				}
				stopped.complete(null);
			}
		}
		void update(VulkanDisplay display){
			display.setSessionSetView(new SessionSetView.Combined(captures.stream().map(c -> c.view).toArray(SessionSetView[]::new)));
		}
	}
	static Runnable attach(LocalLogConnection capture){
		Host host;
		while(true){
			synchronized(LocalDisplayHost.class){
				host = current;
				if(host == null){
					current = host = new Host();
					OWNER.execute(host::run);
				}
				if(!host.closing){
					host.captures.add(capture);
					break;
				}
			}
			host.stopped.join();
		}
		var display = host.ready.join();
		synchronized(LocalDisplayHost.class){
			host.update(display);
		}
		
		Host selected = host;
		
		return () -> {
			boolean last;
			synchronized(LocalDisplayHost.class){
				selected.captures.remove(capture);
				last = selected.captures.isEmpty();
				if(last){
					selected.closing = true;
					display.requestClose();
				}else selected.update(display);
			}
			if(last) selected.stopped.join();
		};
	}
}
