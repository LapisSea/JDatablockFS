package com.lapissea.dfs.inspect.display;

import com.lapissea.dfs.tools.ColorUtils;
import org.testng.annotations.Test;

import java.awt.Color;
import java.util.Random;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class ColTest{
	@Test
	public void brighterMatchesAwtForNormalizedChannels(){
		var samples = new Random(42);
		for(int i = 0; i<256; i++){
			var original = i<4? new Color(i, i, i, 127) : new Color(samples.nextInt(256), samples.nextInt(256), samples.nextInt(256), 127);
			var actual   = new Col(original).brighter();
			var expected = new Col(original.brighter());
			assertEquals(actual.r(), expected.r(), 1.01F/255);
			assertEquals(actual.g(), expected.g(), 1.01F/255);
			assertEquals(actual.b(), expected.b(), 1.01F/255);
			assertEquals(actual.a(), expected.a());
		}
		assertEquals(Col.GREEN.brighter(), Col.GREEN);
	}
	
	@Test
	public void fieldPaletteAndHoverKeepTheirHueAndSaturation(){
		for(String field : new String[]{"size", "capacity", "nextPtr", "value", "name", "data"}){
			var picked = ColorUtils.makeCol(42, field);
			var hsv    = Color.RGBtoHSB(Math.round(picked.r()*255), Math.round(picked.g()*255), Math.round(picked.b()*255), null);
			assertTrue(hsv[1]>=0.59F, "Field palette retains 60–100% saturation");
			assertEquals(hsv[2], 1F);
			var hover = picked.mix(Col.WHITE, 0.2F).a(1);
			assertTrue(Math.min(hover.r(), Math.min(hover.g(), hover.b()))<0.55F, "Hover tint must retain the field color");
			var bright = picked.brighter();
			assertTrue(bright.r()<=1 && bright.g()<=1 && bright.b()<=1, "Normalized colors never overflow to white");
		}
	}
}
