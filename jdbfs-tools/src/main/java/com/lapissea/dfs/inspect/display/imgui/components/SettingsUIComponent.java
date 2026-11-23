package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.Utils;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.DisplaySettings;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.VulkanDisplay;
import com.lapissea.dfs.inspect.display.grid.GridUtils;
import com.lapissea.dfs.inspect.display.imgui.ImGuiImpl;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.imgui.UIComponent;
import com.lapissea.dfs.inspect.display.vk.enums.VkSampleCountFlag;
import com.lapissea.iterableplus.Iters;
import com.lapissea.util.TextUtil;
import com.lapissea.util.UtilL;
import imgui.ImGui;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiPopupFlags;
import imgui.flag.ImGuiSliderFlags;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import imgui.type.ImString;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public final class SettingsUIComponent implements UIComponent{
	
	public record SessionRange(int[] currentFrame, ImInt start, ImInt end){
		
		public int getEnd(int frameCount){
			var rEnd = end.get();
			if(rEnd == -1) rEnd = frameCount;
			return rEnd;
		}
		public int getStart(){
			var rStart = start.get();
			if(rStart == -1) rStart = 1;
			return rStart;
		}
		
		public int getCurrentFrame(){
			return currentFrame[0];
		}
		public void setCurrentFrame(int currentFrame){
			this.currentFrame[0] = currentFrame;
		}
		
		public void frameDelta(int totalFrameCount, int delta){
			var rStart        = getStart();
			var rEnd          = getEnd(totalFrameCount);
			var newFrameIndex = getCurrentFrame() + delta;
			if(delta>0){
				setCurrentFrame(Math.min(newFrameIndex, rEnd));
			}else{
				setCurrentFrame(Math.max(newFrameIndex, rStart));
			}
		}
	}
	
	public final VulkanDisplay vulkanDisplay;
	
	public final ImInt     fpsLimit              = new ImInt(30);
	public final int[]     statsLevel            = {0};
	public final ImBoolean objectGraphOpen       = new ImBoolean();
	public final ImBoolean byteGridOpen          = new ImBoolean(true);
	public final ImBoolean frameDependenciesOpen = new ImBoolean(false);
	public final ImBoolean errorsOpen            = new ImBoolean(false);
	
	public final List<String> hoveredErrors = new ArrayList<>();
	
	public final ImBoolean messagesOpen            = new ImBoolean(true);
	public final ImBoolean frameStacktraceOpen     = new ImBoolean(true);
	public final ImInt     byteGridSampleEnumIndex = new ImInt(2);
	public final ImInt     minBytePixels           = new ImInt((int)GridUtils.ByteGridSize.MIN_BYTE_PIXELS);
	public final ImBoolean hoverCards              = new ImBoolean(true);
	public final ImBoolean drawAllPointers         = new ImBoolean(true);
	public final ImString  currentSessionName      = new ImString();
	
	public final SessionRange currentSessionRange = new SessionRange(new int[1], new ImInt(-1), new ImInt(-1));
	
	public        boolean         lastFrame       = true;
	private final FrameNavigation navigation      = new FrameNavigation();
	private       String          selectedSession = "";
	
	private void saveNavigation(){
		var state = navigation.session(selectedSession);
		
		state.frame = currentSessionRange.getCurrentFrame();
		state.start = currentSessionRange.start().get();
		state.end = currentSessionRange.end().get();
		state.follow = lastFrame;
	}
	
	public void selectSession(String name){
		if(name.equals(selectedSession)) return;
		
		saveNavigation();
		
		selectedSession = name;
		currentSessionName.set(name);
		
		var state = navigation.session(name);
		currentSessionRange.setCurrentFrame(state.frame);
		currentSessionRange.start().set(state.start);
		currentSessionRange.end().set(state.end);
		
		lastFrame = state.follow;
		vulkanDisplay.forceSessionUpdate = true;
	}
	
	public void clampNavigation(int count){
		saveNavigation();
		
		var state = navigation.session(selectedSession);
		
		state.clamp(count);
		
		currentSessionRange.start().set(state.start);
		currentSessionRange.end().set(state.end);
		currentSessionRange.setCurrentFrame(state.frame);
	}
	
	public void seekFrame(int target){ seekFrame(target, false); }
	private void seekFrame(int target, boolean changedControl){
		currentSessionView().ifPresent(ses -> {
			saveNavigation();
			
			var state    = navigation.session(selectedSession);
			int previous = state.frame;
			
			state.seek(target, ses.frameCount());
			
			lastFrame = state.follow;
			if(changedControl || state.frame != previous){
				vulkanDisplay.setFrameData(Optional.of(ses), state.frame);
			}
		});
	}
	
	public void stepFrames(int delta){ seekFrame(currentSessionRange.getCurrentFrame() + delta); }
	private void navigationKeys(){
		if(ImGui.getIO().getWantTextInput() || ImGui.isAnyItemActive() || ImGui.isPopupOpen("", ImGuiPopupFlags.AnyPopup)) return;
		
		var names        = vulkanDisplay.getSessionSetView().getSessionNames().stream().sorted().toList();
		int sessionDelta = ImGui.isKeyPressed(ImGuiKey.UpArrow, true)? -1 : ImGui.isKeyPressed(ImGuiKey.DownArrow, true)? 1 : 0;
		if(sessionDelta != 0 && !names.isEmpty()){
			selectSession(names.get(Math.floorMod(names.indexOf(currentSessionName.get()) + sessionDelta, names.size())));
		}
		int delta = 0;
		if(ImGui.isKeyPressed(ImGuiKey.A, true) || ImGui.isKeyPressed(ImGuiKey.LeftArrow, true)) delta--;
		if(ImGui.isKeyPressed(ImGuiKey.D, true) || ImGui.isKeyPressed(ImGuiKey.RightArrow, true)) delta++;
		if(delta != 0){
			stepFrames(delta);
		}
	}
	
	private final TracePanel tracePanel         = new TracePanel();
	public        String     frameStacktrace;
	public        long       writeIntervalNanos = -1;
	
	VkSampleCountFlag[] samplesSet;
	
	public SettingsUIComponent(VulkanDisplay vulkanDisplay){
		this.vulkanDisplay = vulkanDisplay;
	}
	
	@Override
	public void imRender(DeviceGC deviceGC, TextureRegistry.Scope tScope){
		navigationKeys();
		Panels.window("Settings", () -> {
			generalSettingsUI();
			ImGui.separator();
			
			if(byteGridOpen.get()){
				byteGridUI();
				ImGui.separator();
			}
			if(byteGridOpen.get() || objectGraphOpen.get()){
				sessionUI();
			}
		});
		
		if(frameStacktrace != null && !frameStacktrace.isBlank() && frameStacktraceOpen.get()){
			var trace = frameStacktrace;
			Panels.window("Frame Stacktrace", frameStacktraceOpen, 0, 650, 350, () -> tracePanel.render(List.of(trace)));
		}
	}
	
	private void byteGridUI(){
		ImGui.text("Byte grid:");
		
		if(ImGui.beginCombo("Sample count", sampleName(byteGridSampleEnumIndex.get()))){
			for(int i = 0; i<samplesSet.length; i++){
				var selected = byteGridSampleEnumIndex.get() == i;
				
				if(ImGui.selectable(sampleName(i), selected)){
					byteGridSampleEnumIndex.set(i);
				}
				if(selected) ImGui.setItemDefaultFocus();
			}
			ImGui.endCombo();
		}
		
		ImGui.inputInt("Min byte pixels", minBytePixels);
		
		if(minBytePixels.get()<1) minBytePixels.set(1);
		
		ImGui.sliderScalar("##Min byte pixels", minBytePixels.getData(), 1, 32);
		if(ImGui.isItemHovered()){
			ImGui.setTooltip("Smallest size a byte cell can shrink to, not accounting for zoom");
		}
		
		ImGui.checkbox("Lift hovered structs", hoverCards);
		if(ImGui.isItemHovered()){
			ImGui.setTooltip("Turns hovered structs in to a 2.5D stack of cards\nUseful for inspecting complex types");
		}
		
		ImGui.checkbox("Draw all pointers", drawAllPointers);
		if(ImGui.isItemHovered()){
			ImGui.setTooltip("If on, draws every pointer in scene");
		}
	}
	
	private void sessionUI(){
		if(ImGui.beginCombo("Session", currentSessionName.get())){
			for(String name : vulkanDisplay.getSessionSetView().getSessionNames()){
				var selected = currentSessionName.get().equals(name);
				
				if(ImGui.selectable(name, selected)){
					selectSession(name);
				}
				if(selected) ImGui.setItemDefaultFocus();
			}
			ImGui.endCombo();
		}
		
		var optSession = currentSessionView();
		if(optSession.isPresent()){
			ImGui.separator();
			
			clampNavigation(optSession.get().frameCount());
			sessionRangeUI(optSession.get());
			
			var follow = new ImBoolean(lastFrame);
			
			if(ImGui.checkbox("Follow latest", follow)){
				lastFrame = follow.get();
				if(lastFrame) seekFrame(optSession.get().frameCount());
			}
			
			ImGui.beginDisabled(!vulkanDisplay.getSessionSetView().canDeleteSessions());
			
			if(ImGui.button("Delete session")){
				try{
					vulkanDisplay.getSessionSetView().deleteSession(currentSessionName.get());
					navigation.delete(currentSessionName.get());
					currentSessionName.set("");
					selectedSession = "";
					vulkanDisplay.forceSessionUpdate = true;
				}catch(IOException|RuntimeException e){
					hoveredErrors.clear();
					hoveredErrors.add(Utils.errToStackTrace(e));
					errorsOpen.set(true);
				}
			}
			
			ImGui.endDisabled();
			ImGui.text("Since previous write: " + formatWriteInterval(writeIntervalNanos));
			
			ImGui.separator();
			
			if(enableButton("Frame stacktrace", frameStacktraceOpen.get())){
				frameStacktraceOpen.set(true);
			}
			
		}
	}
	
	public Optional<SessionSetView.SessionView> currentSessionView(){
		var sesName = currentSessionName.get();
		return vulkanDisplay.getSession(sesName);
	}
	
	private void generalSettingsUI(){
		ImGui.text("General settings:");
		
		ImGui.sliderScalar("UI scale", ImGuiImpl.SCALE_MULTIPLIER, 0.2F, 4, "%.2f", ImGuiSliderFlags.Logarithmic);
		ImGui.checkbox("Pop-out windows (restart)", vulkanDisplay.popOutWindows);
		
		if(ImGui.isItemHovered()){
			ImGui.setTooltip("Enables multi window gui layouts. Applies on the next launch" +
			                 (UtilL.getOS() == UtilL.OS.LINUX? "\nWayland breaks this so XWayland is needed if enabled" : ""));
		}
		ImGui.separator();
		
		ImGui.inputInt("FPS Limit", fpsLimit);
		if(fpsLimit.get()<0) fpsLimit.set(0);
		
		ImGui.sliderScalar("##FPS Limit", fpsLimit.getData(), 0, 300);
		ImGui.separator();
		
		ImGui.sliderScalar("View Stats", statsLevel, 0, 2);
		ImGui.checkbox("Object graph", objectGraphOpen);
		ImGui.checkbox("Frame dependencies", frameDependenciesOpen);
		ImGui.separator();
		
		if(enableButton("Byte grid viewer", byteGridOpen.get())){
			byteGridOpen.set(true);
		}
		ImGui.sameLine();
		
		if(enableButton("Errors", errorsOpen.get())) errorsOpen.set(true);
		ImGui.sameLine();
		
		if(enableButton("Messages", messagesOpen.get())){
			messagesOpen.set(true);
		}
	}
	
	private void sessionRangeUI(SessionSetView.SessionView ses){
		ImGui.text("Session range:");
		
		var updated    = false;
		var frameCount = ses.frameCount();
		
		if(frameCount == 0){
			ImGui.text("No frames");
			return;
		}
		
		var rStart = currentSessionRange.getStart();
		var rEnd   = currentSessionRange.getEnd(frameCount);
		
		if(ImGui.sliderScalar("Frame", currentSessionRange.currentFrame, rStart, rEnd, (lastFrame? "*" : "") + "%d")){
			updated = true;
		}
		
		
		var rangeStart          = currentSessionRange.start;
		var rangeEnd            = currentSessionRange.end;
		var currentSessionFrame = currentSessionRange.currentFrame;
		
		if(frameCount>1){
			var snap = rangeStart.get() == currentSessionFrame[0];
			
			if(ImGui.inputInt("Range start", rangeStart)){
				if(snap && rangeStart.get()>0) currentSessionFrame[0] = rangeStart.get();
				updated = true;
			}
			
			if(rangeStart.get() != -1){
				if(rangeStart.get()<1) rangeStart.set(1);
				else if(rangeStart.get()>frameCount) rangeStart.set(frameCount);
			}
			
			snap = rangeEnd.get() == currentSessionFrame[0];
			
			if(ImGui.inputInt("Range end", rangeEnd)){
				if(snap && rangeEnd.get()>rangeStart.get()){
					currentSessionFrame[0] = rangeEnd.get();
				}
				updated = true;
			}
			
			if(rangeEnd.get() != -1){
				if(rangeEnd.get()<rangeStart.get()){
					rangeEnd.set(rangeStart.get());
				}else{
					if(rangeEnd.get()>frameCount) rangeEnd.set(frameCount);
				}
			}
			
			if(ImGui.button("Set start")){
				rangeStart.set(currentSessionFrame[0]);
				updated = true;
			}
			ImGui.sameLine();
			
			if(enableButton("Set end", lastFrame)){
				rangeEnd.set(currentSessionFrame[0]);
				updated = true;
			}
			
		}else{
			rangeStart.set(-1);
			rangeEnd.set(-1);
		}
		if(updated){
			seekFrame(currentSessionFrame[0], true);
		}
	}
	
	public static String formatWriteInterval(long nanos){
		if(nanos<0) return "unavailable (first frame or untimed snapshot)";
		if(nanos<1000) return nanos + " ns";
		if(nanos<1_000_000) return String.format(Locale.ROOT, "%.3f µs", nanos/1000D);
		if(nanos<1_000_000_000) return String.format(Locale.ROOT, "%.3f ms", nanos/1_000_000D);
		return String.format(Locale.ROOT, "%.3f s", nanos/1_000_000_000D);
	}
	
	private boolean enableButton(String label, boolean disabled){
		ImGui.beginDisabled(disabled);
		var clicked = ImGui.button(label);
		ImGui.endDisabled();
		
		return clicked;
	}
	
	public void bindSettings(DisplaySettings settings){
		settings.bind("panels.objectGraph", objectGraphOpen);
		settings.bind("panels.byteGrid", byteGridOpen);
		settings.bind("panels.frameDependencies", frameDependenciesOpen);
		settings.bind("panels.errors", errorsOpen);
		settings.bind("panels.messages", messagesOpen);
		settings.bind("panels.frameStacktrace", frameStacktraceOpen);
		settings.bind("fpsLimit", fpsLimit);
		settings.bind("statsLevel", statsLevel);
		settings.bind("byteGrid.sampleCount", byteGridSampleEnumIndex);
		settings.bind("byteGrid.minBytePixels", minBytePixels);
		settings.bind("byteGrid.hoverCards", hoverCards);
		settings.bind("byteGrid.drawAllPointers", drawAllPointers);
		settings.bind("uiScale", ImGuiImpl.SCALE_MULTIPLIER);
		
		ImGuiImpl.SCALE_MULTIPLIER[0] = Math.clamp(ImGuiImpl.SCALE_MULTIPLIER[0], 0.2F, 4);
		
		fpsLimit.set(Math.max(0, fpsLimit.get()));
		minBytePixels.set(Math.max(1, minBytePixels.get()));
		tracePanel.bindSettings(settings, "stacktrace.trace");
	}
	
	public void setMaxSample(VkSampleCountFlag max){
		
		samplesSet = Iters.from(VkSampleCountFlag.class)
		                  .takeWhile(e -> e.ordinal()<=max.ordinal())
		                  .toArray(VkSampleCountFlag[]::new);
		
		byteGridSampleEnumIndex.set(Math.clamp(byteGridSampleEnumIndex.get(), 0, samplesSet.length - 1));
	}
	
	private String sampleName(int cid){
		return samplesSet[cid].name().substring(1) + " " + TextUtil.plural("sample", cid + 1);
	}
	@Override
	public void unload(TextureRegistry.Scope tScope){ }
}
