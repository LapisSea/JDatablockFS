package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.tools.DrawFont;

/// Font stubs whose glyphs are half as wide as they are tall.
public final class TestFonts{
	
	private TestFonts(){ }
	
	public static final PrimitiveBuffer.FontRednerer HALF_WIDTH = halfWidth(true);
	
	public static PrimitiveBuffer.FontRednerer halfWidth(boolean canDisplay){
		return new PrimitiveBuffer.FontRednerer(){
			@Override
			public boolean canDisplay(char c)                               { return canDisplay; }
			@Override
			public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
		};
	}
}
