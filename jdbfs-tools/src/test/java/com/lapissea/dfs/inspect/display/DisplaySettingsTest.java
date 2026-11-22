package com.lapissea.dfs.inspect.display;

import imgui.type.ImBoolean;
import imgui.type.ImInt;
import org.testng.annotations.Test;

import java.nio.file.Files;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class DisplaySettingsTest{
	@Test
	public void valuesSurviveARestartAndUnknownKeysAreKept() throws Exception{
		var dir  = Files.createTempDirectory("display-settings");
		var path = dir.resolve("display-settings.json");
		try{
			var first = new DisplaySettings(path);
			var open  = new ImBoolean(true);
			var fps   = new ImInt(30);
			var scale = new float[]{1};
			first.bind("panels.a", open);
			first.bind("fps", fps);
			first.bind("scale", scale);
			first.save();
			assertTrue(Files.exists(path));
			
			open.set(false);
			fps.set(144);
			scale[0] = 1.5F;
			first.save();
			
			var second = new DisplaySettings(path);
			var open2  = new ImBoolean(true);
			var fps2   = new ImInt(30);
			var scale2 = new float[]{1};
			second.bind("panels.a", open2);
			second.bind("fps", fps2);
			second.bind("scale", scale2);
			assertFalse(open2.get());
			assertEquals(fps2.get(), 144);
			assertEquals(scale2[0], 1.5F);
			
			// A run that does not bind a key must not erase it.
			var third = new DisplaySettings(path);
			var only  = new ImInt(1);
			third.bind("fps", only);
			only.set(60);
			third.save();
			var fourth = new DisplaySettings(path);
			var back   = new ImBoolean(true);
			fourth.bind("panels.a", back);
			assertFalse(back.get());
		}finally{
			try(var files = Files.list(dir)){ for(var f : files.toList()) Files.delete(f); }
			Files.delete(dir);
		}
	}
	
	@Test
	public void brokenFilesFallBackToDefaults() throws Exception{
		var path = Files.createTempFile("display-settings", ".json");
		try{
			Files.writeString(path, "{not json");
			var settings = new DisplaySettings(path);
			var fps      = new ImInt(30);
			settings.bind("fps", fps);
			assertEquals(fps.get(), 30);
			
			Files.writeString(path, "{\"fps\": \"fast\"}");
			settings = new DisplaySettings(path);
			fps = new ImInt(30);
			settings.bind("fps", fps);
			assertEquals(fps.get(), 30, "A value of the wrong type is ignored");
		}finally{
			Files.deleteIfExists(path);
		}
	}
}
