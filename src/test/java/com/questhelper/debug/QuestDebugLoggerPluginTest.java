package com.questhelper.debug;

import com.questhelper.QuestHelperPlugin;
import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;

/**
 * Starts the client with Quest Helper and the {@link QuestDebugLoggerPlugin}: {@code ./gradlew run -PdebugLogger}
 */
public class QuestDebugLoggerPluginTest
{
	public static void main(String[] args) throws Exception
	{
		ExternalPluginManager.loadBuiltin(QuestHelperPlugin.class, QuestDebugLoggerPlugin.class);
		RuneLite.main(args);
	}
}
