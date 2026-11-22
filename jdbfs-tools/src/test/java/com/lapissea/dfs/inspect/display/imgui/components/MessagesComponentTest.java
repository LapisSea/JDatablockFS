package com.lapissea.dfs.inspect.display.imgui.components;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.grid.RangeMessageSpace;
import com.lapissea.dfs.tools.DrawUtils.Range;
import org.testng.annotations.Test;

import java.util.Arrays;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class MessagesComponentTest{
	
	private static float luma(Col c){ return 0.2126F*c.r() + 0.7152F*c.g() + 0.0722F*c.b(); }
	
	@Test
	public void darkColorsAreLiftedAndBrightOnesKept(){
		var dark = MessagesComponent.readable(Col.BLUE.a(0.3F));
		assertEquals(dark.a(), 1F);
		assertTrue(luma(dark)>=0.549F);
		assertTrue(dark.b()>dark.r() && dark.b()>dark.g(), "Keeps its hue");
		assertEquals(MessagesComponent.readable(Col.ORANGE.a(0.5F)), Col.ORANGE);
	}
	
	@Test
	public void messagesTakeTheColorOfWhatTheyDescribe(){
		var space = new RangeMessageSpace();
		space.addOutline("struct", new Range(0, 10), Col.RED, 2);
		space.addMultiRangeOutline("field", Col.GREEN, 2, List.of(new Range(2, 4), new Range(6, 8)));
		space.add("bits", new Range(2, 3), RangeMessageSpace.HoverEffect.NONE, Col.BLUE);
		space.add("plain", new Range(0, 10));
		var colors = space.collect(2).stream().map(RangeMessageSpace.Message::color).toList();
		// Newest first, so the innermost annotation leads.
		assertEquals(colors, Arrays.asList(null, Col.BLUE, Col.GREEN, Col.RED));
	}
}
