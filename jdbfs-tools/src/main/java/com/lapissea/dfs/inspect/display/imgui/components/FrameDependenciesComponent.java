package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.FrameDependencies;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.imgui.UIComponent;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiTreeNodeFlags;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

public final class FrameDependenciesComponent implements UIComponent{
	private final ImBoolean                                      open;
	private final Supplier<Optional<SessionSetView.SessionView>> selectedSession;
	private final IntSupplier                                    selectedFrame;
	
	private final IntConsumer seek;
	private final ImBoolean   automatic = new ImBoolean(true);
	
	private SessionSetView.SessionView owner;
	private SessionSetView.SessionView pendingOwner;
	
	private CompletableFuture<Optional<FrameDependencies.Layout>> pending;
	
	private FrameDependencies.Layout                                      layout;
	private CompletableFuture<Optional<FrameDependencies.Reconstruction>> measuring;
	private SessionSetView.SessionView                                    measurementOwner;
	private FrameDependencies.Reconstruction                              measurement;
	
	private String  error;
	private boolean unsupported;
	private long    lastRefresh;
	private int     scannedCount = -1;
	private long    scannedVersion;
	
	public FrameDependenciesComponent(SettingsUIComponent settings){
		this(settings.frameDependenciesOpen, settings::currentSessionView, () -> settings.currentSessionRange.getCurrentFrame(), settings::seekFrame);
	}
	public FrameDependenciesComponent(ImBoolean open, Supplier<Optional<SessionSetView.SessionView>> selectedSession, IntSupplier selectedFrame, IntConsumer seek){
		this.open = open;
		this.selectedSession = selectedSession;
		this.selectedFrame = selectedFrame;
		this.seek = seek;
	}
	
	@Override
	public void imRender(DeviceGC gc, TextureRegistry.Scope scope){
		if(!open.get()) return;
		Panels.window("Frame dependencies", open, 0, 850, 500, this::renderContent);
	}
	private void renderContent(){
		{
			var session = selectedSession.get().orElse(null);
			if(owner != session){
				owner = session;
				layout = null;
				error = null;
				unsupported = false;
				scannedCount = -1;
				measurement = null;
			}
			
			if(pending != null && pending.isDone()){
				try{
					var result = pending.join();
					if(pendingOwner == owner){
						layout = result.orElse(null);
						unsupported = result.isEmpty();
						error = null;
					}
				}catch(RuntimeException e){ if(pendingOwner == owner) error = e.getCause() == null? e.toString() : e.getCause().toString(); }
				pending = null;
			}
			
			boolean refresh = ImGui.button("Refresh");
			
			ImGui.sameLine();
			ImGui.checkbox("Auto refresh", automatic);
			ImGui.sameLine();
			
			Boolean expand = ImGui.button("Expand all")? Boolean.TRUE : null;
			
			ImGui.sameLine();
			if(ImGui.button("Collapse all")) expand = Boolean.FALSE;
			if(session == null) ImGui.textUnformatted("Select a session with stored frames.");
			else{
				int count = session.frameCount();
				if(pending == null &&
				   (
					   refresh ||
					   scannedCount == -1 ||
					   automatic.get() &&
					   (
						   count != scannedCount ||
						   session.dependenciesVersion() != scannedVersion
					   ) &&
					   System.nanoTime() - lastRefresh>1_000_000_000L
				   )
				){
					pendingOwner = session;
					scannedCount = count;
					scannedVersion = session.dependenciesVersion();
					lastRefresh = System.nanoTime();
					
					pending = CompletableFuture.supplyAsync(() -> {
						try{
							return session.dependencies().map(FrameDependencies::layout);
						}catch(Exception e){
							throw new CompletionException(e);
						}
					}, task -> Thread.ofVirtual().name("Frame dependency scan").start(task));
				}
				
				ImGui.textUnformatted("Session: " + session.name() + (pending == null? "" : " (reading metadata…)"));
				if(unsupported) ImGui.textUnformatted("This session does not expose stored-frame metadata.");
				if(error != null) ImGui.textWrapped(error);
				
				session.optimizationStatus().ifPresent(status -> {
					ImGui.textWrapped("Idle optimizer: " + status.state() + "; inspected " + status.inspected() + ", rewritten " + status.rewritten());
					if(!status.error().isEmpty()) ImGui.textWrapped(status.error());
				});
				
				if(layout != null){
					if(measuring != null && measuring.isDone()){
						try{
							var result = measuring.join();
							if(measurementOwner == owner) measurement = result.orElse(null);
						}catch(RuntimeException e){
							if(measurementOwner == owner) error = e.getCause() == null? e.toString() : e.getCause().toString();
						}
						measuring = null;
					}
					
					ImGui.beginDisabled(measuring != null || unsupported || session.frameCount() == 0);
					
					if(ImGui.button("Measure selected frame")){
						int index = selectedFrame.getAsInt();
						
						measurementOwner = session;
						measuring = CompletableFuture.supplyAsync(() -> {
							try{
								return session.measureReconstruction(index);
							}catch(Exception e){
								throw new CompletionException(e);
							}
						}, task -> Thread.ofVirtual().name("Frame reconstruction measurement").start(task));
					}
					
					ImGui.endDisabled();
					
					if(measuring != null) ImGui.textUnformatted("Measuring reconstruction…");
					if(measurement != null){
						ImGui.textUnformatted("UID " + measurement.uid() + ": " +
						                      SettingsUIComponent.formatWriteInterval(measurement.nanos()) + " to reconstruct " +
						                      measurement.bytes() + " bytes");
					}
					renderTree(layout, expand);
				}
			}
		}
	}
	
	private void renderTree(FrameDependencies.Layout layout, Boolean expand){
		ImGui.textUnformatted(layout.fullCount() + " full / " + layout.diffCount() + " diff, max chain depth " + layout.maxDepth() + ", payload " + layout.storedBytes() + " bytes");
		ImGui.textUnformatted("Green: full, blue: diff, click a frame to inspect it");
		
		if(ImGui.beginChild("Dependencies", 0, 0, false, ImGuiWindowFlags.HorizontalScrollbar)){
			ImGui.pushID(owner.name());
			int pushed = 0, skip = -1;
			
			for(var row : layout.rows()){
				if(skip>=0 && row.depth()>skip) continue;
				skip = -1;
				
				while(pushed>row.depth()){
					ImGui.treePop();
					pushed--;
				}
				
				var frame = row.frame();
				
				int flags = ImGuiTreeNodeFlags.OpenOnArrow|ImGuiTreeNodeFlags.SpanAvailWidth|ImGuiTreeNodeFlags.DefaultOpen;
				if(!row.children()) flags |= ImGuiTreeNodeFlags.Leaf|ImGuiTreeNodeFlags.NoTreePushOnOpen;
				if(frame.index() == selectedFrame.getAsInt()) flags |= ImGuiTreeNodeFlags.Selected;
				
				if(expand != null) ImGui.setNextItemOpen(expand, ImGuiCond.Always);
				
				ImGui.pushStyleColor(ImGuiCol.Text, row.problem().isEmpty()? (frame.full()? 0.5F : 0.65F) : 1F, row.problem().isEmpty()? 0.85F : 0.4F, frame.full()? 0.55F : 1F, 1F);
				
				String  label  = "Frame " + frame.index() + " / UID " + frame.uid() + " — " + (frame.full()? "FULL" : "DIFF ← " + frame.previousUid()) + " / " + frame.storedBytes() + " B" + (frame.full()? "" : " / " + frame.parts() + " parts") + " / chain " + row.patchBytes() + " B, " + row.patchParts() + " parts###frame" + frame.uid();
				boolean opened = ImGui.treeNodeEx(label, flags);
				
				ImGui.popStyleColor();
				if(ImGui.isItemClicked() && !ImGui.isItemToggledOpen()) seek.accept(frame.index());
				if(ImGui.isItemHovered()){
					ImGui.setTooltip("Depth: " + row.depth() + "\nCumulative patch bytes: " + row.patchBytes() + "\nCumulative parts: " + row.patchParts() + "\nBase + patch payload read: " + row.readBytes() + " bytes" + (frame.newSize()<0? "" : "\nResize to: " + frame.newSize() + " bytes") + (row.problem().isEmpty()? "" : "\n" + row.problem()));
				}
				
				if(row.children()){
					if(opened) pushed++;
					else skip = row.depth();
				}
			}
			
			while(pushed>0){
				ImGui.treePop();
				pushed--;
			}
			ImGui.popID();
		}
		ImGui.endChild();
	}
	@Override
	public void unload(TextureRegistry.Scope scope){ }
}
