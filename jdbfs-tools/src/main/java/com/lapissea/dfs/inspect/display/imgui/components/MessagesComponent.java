package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.TextureRegistry;
import com.lapissea.dfs.inspect.display.imgui.Panels;
import com.lapissea.dfs.inspect.display.imgui.UIComponent;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;

import java.util.List;
import java.util.Objects;

public class MessagesComponent implements UIComponent{
	
	public record Message(String text, Col color){
		public Message(String text){ this(text, null); }
	}
	
	private final List<Message> messages;
	private final String        title;
	private final ImBoolean     open;
	
	public MessagesComponent(List<Message> messages, String title, ImBoolean open){
		this.messages = messages;
		this.title = Objects.requireNonNull(title);
		this.open = Objects.requireNonNull(open);
	}
	
	@Override
	public void imRender(DeviceGC deviceGC, TextureRegistry.Scope tScope){
		if(!open.get()) return;
		
		Panels.window(title, open, ImGuiWindowFlags.HorizontalScrollbar, () -> {
			for(var message : messages){
				ImGui.separator();
				
				if(message.color() == null){
					ImGui.textUnformatted(message.text());
					continue;
				}
				
				var c = readable(message.color());
				
				ImGui.pushStyleColor(ImGuiCol.Text, c.r(), c.g(), c.b(), 1F);
				ImGui.textUnformatted(message.text());
				ImGui.popStyleColor();
			}
		});
	}
	
	static Col readable(Col color){
		var   opaque = color.a(1);
		float luma   = 0.2126F*opaque.r() + 0.7152F*opaque.g() + 0.0722F*opaque.b();
		float target = 0.55F;
		
		if(luma>=target) return opaque;
		return opaque.mix(Col.WHITE, (target - luma)/(1 - luma));
	}
	
	@Override
	public void unload(TextureRegistry.Scope tScope){ }
}
