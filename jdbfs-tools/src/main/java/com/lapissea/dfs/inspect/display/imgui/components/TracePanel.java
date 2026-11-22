package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.DisplaySettings;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiInputTextFlags;
import imgui.flag.ImGuiMouseButton;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.List;

public final class TracePanel{
	
	public record Segment(String text, Col color){ }
	
	public record Frame(String className, String method, String location){
		public String qualifiedMethod(){ return className + "." + method; }
		public String simpleClassName(){
			var name = className.substring(className.lastIndexOf('.') + 1);
			int nest = name.indexOf('$');
			return nest == -1? name : name.substring(0, nest);
		}
	}
	
	public static Frame frame(String line){
		if(!isFrame(line)) return null;
		var rest = line.stripLeading().substring(3);
		
		String location = null;
		
		int open = rest.lastIndexOf('(');
		if(open != -1 && rest.endsWith(")")){
			location = rest.substring(open + 1, rest.length() - 1);
			rest = rest.substring(0, open);
		}
		
		rest = rest.substring(rest.lastIndexOf('/') + 1);
		
		int dot = rest.lastIndexOf('.');
		if(dot == -1) return null;
		
		return new Frame(rest.substring(0, dot), rest.substring(dot + 1), location);
	}
	
	private static final String WRITE_EVENT_HEADER = ": writeEvent";
	
	private static final List<String> SEND_PACKAGES = List.of("com.lapissea.dfs.io.", "com.lapissea.dfs.inspect.");
	
	private static final Col AT       = new Col(1, 100/255F, 100/255F);
	private static final Col MODULE   = new Col(1, 200/255F, 200/255F);
	private static final Col DOT      = AT;
	private static final Col METHOD   = new Col(200/255F, 200/255F, 1);
	private static final Col PAREN    = new Col(100/255F, 1, 100/255F);
	private static final Col LOCATION = new Col(200/255F, 1, 200/255F);
	private static final Col HEADER   = new Col(1, 0.65F, 0.55F);
	private static final Col HIDDEN   = new Col(0.6F, 0.6F, 0.6F);
	
	private final ImBoolean wrap     = new ImBoolean(false);
	private final ImBoolean skipImpl = new ImBoolean(false);
	private final ImBoolean colors   = new ImBoolean(true);
	private final ImBoolean select   = new ImBoolean(false);
	
	private final ImString selectText = new ImString();
	private       String   selectSource;
	private       String   menuLine;
	
	public void bindSettings(DisplaySettings settings, String prefix){
		settings.bind(prefix + ".wrap", wrap);
		settings.bind(prefix + ".skipImpl", skipImpl);
		settings.bind(prefix + ".colors", colors);
		settings.bind(prefix + ".selectable", select);
	}
	
	public static List<String> lines(String trace, boolean skipImpl){
		var source = List.of(trace.split("\\R", -1));
		if(!skipImpl) return source;
		
		var result = new ArrayList<String>();
		int start  = 0;
		if(!source.isEmpty() && source.getFirst().endsWith(WRITE_EVENT_HEADER)){
			result.add(source.getFirst());
			
			int entry = 1;
			while(entry + 1<source.size() && isSendFrame(source.get(entry + 1))) entry++;
			if(entry<source.size() && isSendFrame(source.get(entry))){
				if(entry>1){
					result.add(hiddenLine(entry - 1, "write delivery"));
				}
			}
			
			start = entry;
		}
		
		int skipped = 0;
		for(int i = start; i<source.size(); i++){
			var line = source.get(i);
			if(isFrame(line) && line.contains(".impl.") && !line.contains("Transaction")){
				skipped++;
				continue;
			}
			
			if(skipped>0){
				result.add(hiddenLine(skipped, "implementation"));
				skipped = 0;
			}
			
			result.add(line);
		}
		if(skipped>0){
			result.add(hiddenLine(skipped, "implementation"));
		}
		return List.copyOf(result);
	}
	
	private static String hiddenLine(int count, String kind){
		return "\t... " + count + " " + kind + " frame" + (count == 1? "" : "s") + " hidden";
	}
	
	private static boolean isFrame(String line){
		return line.stripLeading().startsWith("at ");
	}
	private static boolean isSendFrame(String line){
		if(!isFrame(line)) return false;
		
		var text   = line.stripLeading().substring(3);
		int module = text.indexOf('/');
		int paren  = text.indexOf('(');
		
		if(module != -1 && (paren == -1 || module<paren)) text = text.substring(module + 1);
		
		for(var pkg : SEND_PACKAGES){
			if(text.startsWith(pkg)) return true;
		}
		
		return false;
	}
	
	public static List<Segment> segments(String line){
		var text   = line.stripLeading();
		var indent = text.length() == line.length()? "" : "    ";
		
		if(text.startsWith("… ") || text.startsWith("... ")) return List.of(new Segment(indent + text, HIDDEN));
		if(!text.startsWith("at ")) return text.isEmpty()? List.of() : List.of(new Segment(indent + text, HEADER));
		
		var result = new ArrayList<Segment>();
		result.add(new Segment(indent + "at ", AT));
		
		var rest = text.substring(3);
		
		String location = null;
		int    open     = rest.lastIndexOf('(');
		
		if(open != -1 && rest.endsWith(")")){
			location = rest.substring(open + 1, rest.length() - 1);
			rest = rest.substring(0, open);
		}
		
		int module = rest.lastIndexOf('/');
		if(module != -1){
			result.add(new Segment(rest.substring(0, module + 1), MODULE));
			rest = rest.substring(module + 1);
		}
		
		String method = null;
		int    dot    = rest.lastIndexOf('.');
		
		if(location != null && dot != -1){
			method = rest.substring(dot + 1);
			rest = rest.substring(0, dot + 1);
		}
		
		int from = 0;
		for(int i = 0; i<rest.length(); i++){
			if(rest.charAt(i) != '.') continue;
			
			if(from<i){
				result.add(new Segment(rest.substring(from, i), null));
			}
			
			result.add(new Segment(".", DOT));
			from = i + 1;
		}
		
		if(from<rest.length()) result.add(new Segment(rest.substring(from), null));
		
		if(method != null) result.add(new Segment(method, METHOD));
		if(location != null){
			result.add(new Segment("(", PAREN));
			result.add(new Segment(location, LOCATION));
			result.add(new Segment(")", PAREN));
		}
		
		return result;
	}
	
	public void render(List<String> traces){
		ImGui.checkbox("Wrap", wrap);
		ImGui.sameLine();
		
		ImGui.checkbox("Skip impl package", skipImpl);
		ImGui.sameLine();
		
		ImGui.checkbox("Colors", colors);
		ImGui.sameLine();
		
		ImGui.checkbox("Selectable", select);
		if(ImGui.isItemHovered())
			ImGui.setTooltip("Plain text that can be selected with the mouse and copied with Ctrl+C.\nRight click a line in the colored view to copy its parts.");
		if(ImGui.button("Print to console")) for(String trace : traces) System.out.println(trace);
		ImGui.sameLine();
		
		if(ImGui.button("Copy full trace")) ImGui.setClipboardText(String.join("\n\n", traces));
		ImGui.separator();
		
		if(select.get()){
			renderSelectable(traces);
			return;
		}
		
		if(ImGui.beginChild("Trace", 0, 0, false, wrap.get()? 0 : ImGuiWindowFlags.HorizontalScrollbar)){
			float width = ImGui.getContentRegionAvailX();
			ImGui.pushStyleVar(ImGuiStyleVar.ItemSpacing, ImGui.getStyle().getItemSpacingX(), 0);
			
			for(String trace : traces){
				for(String line : lines(trace, skipImpl.get())){
					List<Segment> segs;
					
					if(colors.get()) segs = segments(line);
					else{
						var text = line.stripLeading();
						segs = text.isEmpty()? List.of() : List.of(new Segment((text.length() == line.length()? "" : "    ") + text, null));
					}
					
					ImGui.beginGroup();
					drawLine(segs, wrap.get(), width);
					ImGui.endGroup();
					
					if(ImGui.isItemHovered() && ImGui.isMouseReleased(ImGuiMouseButton.Right)){
						menuLine = line;
						ImGui.openPopup("traceLineMenu");
					}
				}
				
				ImGui.separator();
			}
			
			ImGui.popStyleVar();
			renderLineMenu();
		}
		
		ImGui.endChild();
	}
	
	private void renderSelectable(List<String> traces){
		var text = new StringBuilder();
		
		for(String trace : traces){
			for(String line : lines(trace, skipImpl.get())){
				var stripped = line.stripLeading();
				text.append(stripped.length() == line.length()? "" : "    ").append(stripped).append('\n');
			}
			text.append('\n');
		}
		
		var str = text.toString();
		if(!str.equals(selectSource)){
			selectSource = str;
			selectText.set(str, true, 0);
		}
		
		ImGui.pushStyleVar(ImGuiStyleVar.FramePadding, 0, 0);
		ImGui.pushStyleColor(ImGuiCol.FrameBg, 0, 0, 0, 0);
		ImGui.inputTextMultiline("##traceText", selectText, -1, -1, ImGuiInputTextFlags.ReadOnly);
		ImGui.popStyleColor();
		ImGui.popStyleVar();
	}
	
	private void renderLineMenu(){
		if(!ImGui.beginPopup("traceLineMenu")) return;
		
		var line  = menuLine == null? "" : menuLine.strip();
		var frame = frame(line);
		
		if(frame != null){
			copyItem("Class", frame.className());
			copyItem("Simple class", frame.simpleClassName());
			copyItem("Method", frame.qualifiedMethod());
			if(frame.location() != null) copyItem("Location", frame.location());
			ImGui.separator();
		}
		
		copyItem("Line", line);
		ImGui.endPopup();
	}
	
	private static void copyItem(String what, String value){
		if(ImGui.menuItem("Copy " + what.toLowerCase() + ": " + value)) ImGui.setClipboardText(value);
	}
	
	private static void drawLine(List<Segment> segments, boolean wrap, float width){
		if(segments.isEmpty()){
			ImGui.textUnformatted("");
			return;
		}
		
		float x = 0;
		for(var seg : segments){
			var text = seg.text();
			while(!text.isEmpty()){
				int n = text.length();
				if(wrap){
					n = fit(text, width - x);
					if(n == 0){
						if(x>0){
							x = 0;
							continue;
						}
						n = 1;
					}
				}
				
				var part = text.substring(0, n);
				if(x>0) ImGui.sameLine(0, 0);
				
				if(seg.color() == null) ImGui.textUnformatted(part);
				else ImGui.textColored(seg.color().r(), seg.color().g(), seg.color().b(), 1, part);
				
				text = text.substring(n);
				x = text.isEmpty()? x + ImGui.calcTextSizeX(part) : 0;
			}
		}
	}
	
	private static int fit(String text, float width){
		if(ImGui.calcTextSizeX(text)<=width) return text.length();
		
		int lo = 0, hi = text.length();
		
		while(lo<hi){
			int mid = (lo + hi + 1) >>> 1;
			if(ImGui.calcTextSizeX(text.substring(0, mid))<=width) lo = mid;
			else hi = mid - 1;
		}
		
		return lo;
	}
}
