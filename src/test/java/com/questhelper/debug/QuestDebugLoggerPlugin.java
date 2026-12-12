package com.questhelper.debug;

import com.questhelper.QuestHelperPlugin;
import com.questhelper.panel.PanelDetails;
import com.questhelper.panel.TopLevelPanelDetails;
import com.questhelper.questinfo.QuestHelperQuest;
import com.questhelper.questinfo.QuestVarPlayer;
import com.questhelper.questinfo.QuestVarbits;
import com.questhelper.questhelpers.BasicQuestHelper;
import com.questhelper.questhelpers.QuestHelper;
import com.questhelper.requirements.Requirement;
import com.questhelper.steps.ConditionalStep;
import com.questhelper.steps.DetailedQuestStep;
import com.questhelper.steps.NpcStep;
import com.questhelper.steps.ObjectStep;
import com.questhelper.steps.QuestStep;
import java.io.BufferedWriter;
import java.awt.event.KeyEvent;
import net.runelite.client.input.KeyListener;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.MenuAction;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.QuestState;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.NpcID;
import net.runelite.api.gameval.ObjectID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.RuneLite;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.game.ItemManager;
import net.runelite.client.input.KeyManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.ui.overlay.components.LayoutableRenderableEntity;
import net.runelite.client.ui.overlay.components.LineComponent;
import net.runelite.client.ui.overlay.components.PanelComponent;
import net.runelite.client.util.Text;

/**
 * Debug logger for testing quest helpers. Not part of the plugin.
 * Writes varbit/varp changes, game messages, dialogs, clicks, inventory changes
 * and the active quest helper step to ~/.runelite/logs/questdebug-YYYY-MM-DD.log
 * <p>
 * Each line starts with the time and the game tick in brackets.
 * <p>
 * Start the client with {@code ./gradlew run -PdebugLogger} to load it next to Quest Helper.
 * <p>
 * Your own character name is replaced with {@code <me>}, and other players' chat and names are
 * never written. Still read a log before posting it: it has positions, items and dialog text.
 */
@PluginDescriptor(name = "Quest Debug Logger", description = "Local test helper: logs quest-relevant events to a file", enabledByDefault = true)
public class QuestDebugLoggerPlugin extends Plugin
{
	private static final Logger log = LoggerFactory.getLogger(QuestDebugLoggerPlugin.class);
	// Titles DetailedQuestStep puts above the requirement lines in the overlay
	private static final List<String> OVERLAY_SECTIONS = List.of("Requirements:", "Recommended:", "Teleports:");
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

	@Inject
	private Client client;

	@Inject
	private PluginManager pluginManager;

	@Inject
	private ItemManager itemManager;

	@Inject
	private KeyManager keyManager;

	private BufferedWriter writer;
	private final Map<Integer, String> varbitNames = new HashMap<>();
	private final Map<Integer, String> varpNames = new HashMap<>();
	private final Map<Integer, String> npcNames = new HashMap<>();
	private final Map<Integer, String> objectNames = new HashMap<>();
	private final Map<Integer, Integer> lastVarbit = new HashMap<>();
	private final Map<Integer, Integer> lastVarp = new HashMap<>();
	private Map<Integer, Integer> lastInventory;
	private Map<Integer, Integer> lastWorn;
	private String lastHighlight;
	private String lastRequirements;
	private String lastStep;
	private String lastDialog;
	// Ticks since login; vars that are 0 at login are never sent, so their first change has no old value until seeded
	private int ticksSinceLogin = -1;
	// Dialog options on screen, for the number keys (index 0 is the title)
	private volatile List<String> shownOptions;
	private int lastStepTick;
	private QuestHelperQuest lastQuest;
	private QuestState lastQuestState;
	private QuestHelper lastDumpedQuest;
	private GameState lastGameState;
	// Vars before a world hop or reconnect. While set, var changes are only counted;
	// a few ticks after login the real differences are written, instead of thousands of reset-and-resend lines
	private Map<Integer, Integer> resyncVarbits;
	private Map<Integer, Integer> resyncVarps;
	private GameState resyncReason;
	private int resyncHidden;
	private int resyncTicks = -1;
	private String lastStepState;
	// Replaced with <me> in every line, so logs can be shared
	private volatile String playerName;
	// The helper of the last selected quest, to say why it closed
	private QuestHelper lastHelper;
	// Values the quest var took since the last tick. It can pass a value without a step and move on in the same tick
	// (20 -> 21 -> 22): the helper closes at 21, but by the next tick the var already reads 22
	private final List<Integer> questVarsThisTick = new ArrayList<>();
	private String lastOverlay;

	// Choosing a dialog option with a number key is not a menu click, so listen to the keys too
	private final KeyListener dialogKeys = new KeyListener()
	{
		@Override
		public void keyTyped(KeyEvent e)
		{
		}

		@Override
		public void keyPressed(KeyEvent e)
		{
			List<String> options = shownOptions;
			char c = e.getKeyChar();
			if (options != null && c >= '1' && c <= '9' && c - '0' < options.size())
			{
				write("CHOSE " + stripHint(options.get(c - '0')) + " (key " + c + ")");
			}
		}

		@Override
		public void keyReleased(KeyEvent e)
		{
		}
	};

	@Override
	protected void startUp() throws IOException
	{
		loadNames(VarbitID.class, varbitNames);
		loadNames(VarPlayerID.class, varpNames);
		loadNames(NpcID.class, npcNames);
		loadNames(ObjectID.class, objectNames);
		File file = new File(RuneLite.LOGS_DIR, "questdebug-" + LocalDate.now() + ".log");
		writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		write("=== Quest Debug Logger started, file " + file.getName());
		keyManager.registerKeyListener(dialogKeys);
	}

	@Override
	protected void shutDown() throws IOException
	{
		keyManager.unregisterKeyListener(dialogKeys);
		if (writer != null)
		{
			write("=== Quest Debug Logger stopped");
			writer.close();
			writer = null;
		}
	}

	private static void loadNames(Class<?> clazz, Map<Integer, String> target)
	{
		for (Field f : clazz.getFields())
		{
			if (Modifier.isStatic(f.getModifiers()) && f.getType() == int.class)
			{
				try
				{
					target.putIfAbsent(f.getInt(null), f.getName());
				}
				catch (IllegalAccessException ignored)
				{
				}
			}
		}
	}

	private static boolean isNoise(String name)
	{
		return name != null && (name.startsWith("DATE_") || name.contains("CLOCK") || name.startsWith("SBH_"));
	}

	private synchronized void write(String line)
	{
		if (writer == null)
		{
			return;
		}
		try
		{
			// Chat messages put a non-breaking space between the words of a name, dialog widgets a normal one
			line = line.replace('\u00A0', ' ');
			String name = playerName;
			if (name != null && !name.isEmpty())
			{
				line = line.replace(name.replace('\u00A0', ' '), "<me>");
			}
			writer.write(LocalTime.now().format(TIME) + " [" + client.getTickCount() + "] " + line);
			writer.newLine();
			writer.flush();
		}
		catch (IOException e)
		{
			log.warn("questdebug write failed", e);
		}
	}

	private String location()
	{
		Player p = client.getLocalPlayer();
		if (p == null)
		{
			return "?";
		}
		WorldPoint wp = WorldPoint.fromLocalInstance(client, p.getLocalLocation());
		return wp == null ? "?" : wp.getX() + "," + wp.getY() + "," + wp.getPlane();
	}

	// On logout the client resets all vars to 0, and on login sends them again: neither is a real change
	@Subscribe
	public void onGameStateChanged(GameStateChanged e)
	{
		GameState state = e.getGameState();
		if (state != lastGameState)
		{
			write("GAMESTATE " + lastGameState + " -> " + state + " @" + location());
			lastGameState = state;
		}

		boolean seeded = ticksSinceLogin > 3;
		if ((state == GameState.HOPPING || state == GameState.CONNECTION_LOST) && seeded && resyncVarbits == null)
		{
			resyncVarbits = new HashMap<>(lastVarbit);
			resyncVarps = new HashMap<>(lastVarp);
			resyncReason = state;
			resyncHidden = 0;
			resyncTicks = -1;
		}
		else if (state == GameState.LOGIN_SCREEN || (state == GameState.HOPPING && resyncVarbits == null))
		{
			lastVarbit.clear();
			lastVarp.clear();
			ticksSinceLogin = -1;
			resyncVarbits = null;
			resyncVarps = null;
		}
		else if (state == GameState.LOGGED_IN)
		{
			if (resyncVarbits != null && resyncTicks < 0)
			{
				resyncTicks = 0;
			}
			else if (ticksSinceLogin < 0)
			{
				ticksSinceLogin = 0;
			}
		}
	}

	// A few ticks after a world hop or reconnect: write every var that really differs from before, and how many updates were hidden
	private void finishResync()
	{
		if (resyncVarbits == null || resyncTicks < 0 || ++resyncTicks <= 3)
		{
			return;
		}
		int changes = 0;
		Map<Integer, Integer> nowVarbits = new HashMap<>();
		for (int id : varbitNames.keySet())
		{
			try
			{
				nowVarbits.put(id, client.getVarbitValue(id));
			}
			catch (RuntimeException ignored)
			{
			}
		}
		for (Map.Entry<Integer, Integer> v : nowVarbits.entrySet())
		{
			Integer old = resyncVarbits.get(v.getKey());
			String name = varbitNames.get(v.getKey());
			if (old != null && !old.equals(v.getValue()) && !isNoise(name))
			{
				write("VARBIT " + name + "(" + v.getKey() + ") " + old + " -> " + v.getValue() + " (resync) @" + location());
				changes++;
			}
		}
		Map<Integer, Integer> nowVarps = new HashMap<>();
		int[] varps = client.getVarps();
		for (int id = 0; id < varps.length; id++)
		{
			nowVarps.put(id, varps[id]);
			Integer old = resyncVarps.get(id);
			String name = varpNames.getOrDefault(id, "?");
			if (old != null && old != varps[id] && !isNoise(name))
			{
				write("VARP " + name + "(" + id + ") " + old + " -> " + varps[id] + " (resync)");
				changes++;
			}
		}
		lastVarbit.clear();
		lastVarbit.putAll(nowVarbits);
		lastVarp.clear();
		lastVarp.putAll(nowVarps);
		write("VARS resync after " + resyncReason + ": " + resyncHidden + " updates hidden, " + changes + " real changes written above");
		resyncVarbits = null;
		resyncVarps = null;
		resyncTicks = -1;
		lastDumpedQuest = null;
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged e)
	{
		if (resyncVarbits != null)
		{
			resyncHidden++;
			return;
		}
		GameState state = client.getGameState();
		if (state != GameState.LOGGED_IN && state != GameState.LOADING)
		{
			lastVarbit.remove(e.getVarbitId());
			lastVarp.remove(e.getVarpId());
			return;
		}
		if (lastHelper != null && lastHelper.getQuest() != null)
		{
			Object varbit = readField(lastHelper.getQuest(), "varbit");
			Object varp = readField(lastHelper.getQuest(), "varPlayer");
			if ((varbit instanceof QuestVarbits && e.getVarbitId() == ((QuestVarbits) varbit).getId())
				|| (varbit == null && varp instanceof QuestVarPlayer && e.getVarbitId() == -1 && e.getVarpId() == ((QuestVarPlayer) varp).getId()))
			{
				questVarsThisTick.add(e.getValue());
			}
		}
		if (e.getVarbitId() != -1)
		{
			String name = varbitNames.getOrDefault(e.getVarbitId(), "?");
			Integer old = lastVarbit.put(e.getVarbitId(), e.getValue());
			// old == null: first value after login, not a change
			if (old != null && !isNoise(name) && !Objects.equals(old, e.getValue()))
			{
				write("VARBIT " + name + "(" + e.getVarbitId() + ") " + old + " -> " + e.getValue() + " @" + location());
			}
		}
		else if (e.getVarpId() != -1)
		{
			String name = varpNames.getOrDefault(e.getVarpId(), "?");
			Integer old = lastVarp.put(e.getVarpId(), e.getValue());
			if (old != null && !isNoise(name) && !Objects.equals(old, e.getValue()))
			{
				write("VARP " + name + "(" + e.getVarpId() + ") " + old + " -> " + e.getValue());
			}
		}
	}

	// A few ticks after login, record the current value of every var, so that the first real change is logged too
	private void seedVars()
	{
		if (ticksSinceLogin < 0 || ticksSinceLogin > 3)
		{
			return;
		}
		if (++ticksSinceLogin <= 3)
		{
			return;
		}
		for (int id : varbitNames.keySet())
		{
			try
			{
				lastVarbit.putIfAbsent(id, client.getVarbitValue(id));
			}
			catch (RuntimeException ignored)
			{
			}
		}
		int[] varps = client.getVarps();
		for (int id = 0; id < varps.length; id++)
		{
			lastVarp.putIfAbsent(id, varps[id]);
		}
		write("VARS seeded " + lastVarbit.size() + " varbits, " + lastVarp.size() + " varps");
		lastDumpedQuest = null;
	}

	// Non-zero varbits that share the prefix of the quest's own varbit (ENAKH_QUEST -> ENAKH_*), written once per quest and login
	private void dumpQuestVars(QuestHelper quest)
	{
		if (quest == lastDumpedQuest || ticksSinceLogin <= 3)
		{
			return;
		}
		lastDumpedQuest = quest;
		if (quest == null || quest.getQuest() == null)
		{
			return;
		}
		Object varbit = readField(quest.getQuest(), "varbit");
		if (!(varbit instanceof QuestVarbits))
		{
			return;
		}
		String name = varbitNames.get(((QuestVarbits) varbit).getId());
		if (name == null || name.indexOf('_') < 0)
		{
			return;
		}
		String prefix = name.substring(0, name.indexOf('_') + 1);
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<Integer, String> v : varbitNames.entrySet())
		{
			if (!v.getValue().startsWith(prefix))
			{
				continue;
			}
			int value;
			try
			{
				value = client.getVarbitValue(v.getKey());
			}
			catch (RuntimeException ex)
			{
				continue;
			}
			if (value != 0)
			{
				sb.append(' ').append(v.getValue()).append('=').append(value);
			}
		}
		write("VARS " + prefix + "*:" + sb);
	}

	@Subscribe
	public void onChatMessage(ChatMessage e)
	{
		ChatMessageType t = e.getType();
		// Only game/system messages, never other players' chat
		if (t == ChatMessageType.GAMEMESSAGE || t == ChatMessageType.MESBOX || t == ChatMessageType.SPAM
			|| t == ChatMessageType.ENGINE || t == ChatMessageType.DIALOG)
		{
			write("CHAT " + t + ": " + Text.removeTags(e.getMessage()) + " @" + location());
		}
	}

	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked e)
	{
		MenuAction action = e.getMenuAction();
		if (action == MenuAction.WIDGET_CONTINUE && e.getParam1() == InterfaceID.Chatmenu.OPTIONS)
		{
			Widget options = client.getWidget(InterfaceID.Chatmenu.OPTIONS);
			Widget chosen = options == null ? null : options.getChild(e.getParam0());
			if (chosen != null)
			{
				write("CHOSE " + stripHint(Text.removeTags(chosen.getText())) + " (click)");
			}
		}
		// Never write other players' names
		String target = action.name().contains("PLAYER") ? "<player>" : Text.removeTags(e.getMenuTarget());
		write("CLICK " + Text.removeTags(e.getMenuOption()) + " | " + target
			+ " | action=" + action + " id=" + e.getId() + npcInfo(e) + itemInfo(e) + objectLocation(e) + " @" + location());
	}

	// For NPC clicks the menu id is the NPC's index in the scene, so look up the real NPC id and position
	private String npcInfo(MenuOptionClicked e)
	{
		if (!e.getMenuAction().name().contains("NPC"))
		{
			return "";
		}
		NPC npc = client.getTopLevelWorldView().npcs().byIndex(e.getId());
		if (npc == null)
		{
			return " npc=?";
		}
		return " npc=" + npc.getId() + " " + npcNames.getOrDefault(npc.getId(), "?") + " at=" + point(npc);
	}

	// Item ids of "Use X -> Y": the selected item and the item clicked on
	private String itemInfo(MenuOptionClicked e)
	{
		StringBuilder sb = new StringBuilder();
		if (e.getMenuAction().name().startsWith("WIDGET_TARGET_ON"))
		{
			Widget selected = client.getSelectedWidget();
			if (selected != null && selected.getItemId() > 0)
			{
				sb.append(" selected=").append(selected.getItemId());
			}
		}
		if (e.getItemId() > 0)
		{
			sb.append(" item=").append(e.getItemId());
		}
		return sb.toString();
	}

	// Position of an NPC, translated out of instances like the player's location
	private String point(NPC npc)
	{
		WorldPoint p = npc.getLocalLocation() == null ? null : WorldPoint.fromLocalInstance(client, npc.getLocalLocation());
		return p == null ? "?" : p.getX() + "," + p.getY() + "," + p.getPlane();
	}

	// The tile of the clicked object, from the scene coordinates in the menu entry
	private String objectLocation(MenuOptionClicked e)
	{
		if (!e.getMenuAction().name().contains("GAME_OBJECT"))
		{
			return "";
		}
		net.runelite.api.WorldView wv = client.getTopLevelWorldView();
		WorldPoint wp = WorldPoint.fromLocalInstance(client, net.runelite.api.coords.LocalPoint.fromScene(e.getParam0(), e.getParam1(), wv));
		return wp == null ? "" : " at=" + wp.getX() + "," + wp.getY() + "," + wp.getPlane();
	}

	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged e)
	{
		if (e.getContainerId() == InventoryID.WORN)
		{
			Map<Integer, Integer> now = countItems(e.getItemContainer());
			logItemDiff("WORN", lastWorn, now);
			lastWorn = now;
			return;
		}
		if (e.getContainerId() != InventoryID.INV)
		{
			return;
		}
		Map<Integer, Integer> now = countItems(e.getItemContainer());
		logItemDiff("INV", lastInventory, now);
		lastInventory = now;
	}

	private void logItemDiff(String prefix, Map<Integer, Integer> lastItems, Map<Integer, Integer> now)
	{
		if (lastItems != null)
		{
			List<String> diff = new ArrayList<>();
			for (Map.Entry<Integer, Integer> en : now.entrySet())
			{
				int before = lastItems.getOrDefault(en.getKey(), 0);
				if (before != en.getValue())
				{
					diff.add(itemName(en.getKey()) + "(" + en.getKey() + ") " + before + " -> " + en.getValue());
				}
			}
			for (Map.Entry<Integer, Integer> en : lastItems.entrySet())
			{
				if (!now.containsKey(en.getKey()))
				{
					diff.add(itemName(en.getKey()) + "(" + en.getKey() + ") " + en.getValue() + " -> 0");
				}
			}
			if (!diff.isEmpty())
			{
				write(prefix + " " + String.join("; ", diff));
			}
		}
	}

	private String itemName(int id)
	{
		try
		{
			return itemManager.getItemComposition(id).getName();
		}
		catch (Exception ex)
		{
			return "?";
		}
	}

	private static Map<Integer, Integer> countItems(ItemContainer c)
	{
		Map<Integer, Integer> m = new HashMap<>();
		if (c != null)
		{
			for (Item i : c.getItems())
			{
				if (i.getId() > 0)
				{
					m.merge(i.getId(), i.getQuantity(), Integer::sum);
				}
			}
		}
		return m;
	}

	@Subscribe
	public void onGameTick(GameTick e)
	{
		Player me = client.getLocalPlayer();
		if (me != null && me.getName() != null)
		{
			playerName = me.getName();
		}
		finishResync();
		seedVars();
		logDialog();
		QuestHelperPlugin questHelper = questHelperPlugin();
		if (questHelper != null)
		{
			QuestHelper quest = questHelper.getSelectedQuest();
			logStep(questHelper, quest);
			logStepState(quest);
			logActiveStepState(activeStep(quest));
		}
		questVarsThisTick.clear();
	}

	private void logDialog()
	{
		String dialog = null;
		Widget npcName = client.getWidget(InterfaceID.ChatLeft.NAME);
		Widget npcText = client.getWidget(InterfaceID.ChatLeft.TEXT);
		Widget playerText = client.getWidget(InterfaceID.ChatRight.TEXT);
		Widget options = client.getWidget(InterfaceID.Chatmenu.OPTIONS);
		if (npcText != null && !npcText.isHidden())
		{
			dialog = "NPC " + (npcName != null ? Text.removeTags(npcName.getText()) : "?") + ": " + Text.removeTags(npcText.getText());
		}
		else if (playerText != null && !playerText.isHidden())
		{
			dialog = "PLAYER: " + Text.removeTags(playerText.getText());
		}
		else if (options != null && !options.isHidden() && options.getDynamicChildren() != null)
		{
			List<String> opts = new ArrayList<>();
			for (Widget w : options.getDynamicChildren())
			{
				String txt = Text.removeTags(w.getText());
				if (!txt.isEmpty())
				{
					opts.add(txt);
				}
			}
			dialog = "OPTIONS: " + String.join(" | ", opts);
			shownOptions = opts;
		}
		if (dialog == null || !dialog.startsWith("OPTIONS"))
		{
			shownOptions = null;
		}
		if (dialog != null && !dialog.equals(lastDialog))
		{
			write("DIALOG " + dialog);
		}
		lastDialog = dialog;
	}

	private void logStep(QuestHelperPlugin plugin, QuestHelper quest)
	{
		dumpQuestVars(quest);
		logQuestState(quest);
		logHelperClosed(quest);
		String step = "none";
		QuestStep active = null;
		if (quest != null && quest.getCurrentStep() != null)
		{
			active = quest.getCurrentStep().getActiveStep();
			String text = active != null && active.getText() != null ? String.join(" ", active.getText()) : "?";
			String name = active != null ? active.getClass().getSimpleName() : "?";
			String questName = quest.getQuest() != null ? quest.getQuest().getName() : quest.getClass().getSimpleName();
			step = questName + " [questvar=" + safeVar(quest) + "] " + name + ": " + text;
		}
		if (!step.equals(lastStep))
		{
			int tick = client.getTickCount();
			// A step shown for at most one tick usually means a zone or condition does not join up
			if (lastStep != null && !lastStep.equals("none") && !step.equals("none") && tick - lastStepTick <= 1)
			{
				write("FLICKER " + lastStep + " (only " + (tick - lastStepTick) + " ticks)");
			}
			lastStepTick = tick;
			write("STEP " + step + " @" + location());
			lastStep = step;
			if (active != null && !isInSidebar(quest, active, client))
			{
				write("PANEL step not in sidebar: " + String.join(" ", active.getText() == null ? List.of("?") : active.getText()));
			}
		}
		logOverlay(plugin, quest, active);
	}

	// When the helper closes, say why: a quest var without a step closes it right away
	private void logHelperClosed(QuestHelper quest)
	{
		if (quest != null)
		{
			lastHelper = quest;
			return;
		}
		if (lastHelper == null)
		{
			return;
		}
		QuestHelper closed = lastHelper;
		lastHelper = null;
		String name = closed.getQuest() != null ? closed.getQuest().getName() : closed.getClass().getSimpleName();
		String var = safeVar(closed);
		String reason;
		try
		{
			Integer missing = null;
			if (closed instanceof BasicQuestHelper && ((BasicQuestHelper) closed).getStepList() != null)
			{
				List<Integer> values = new ArrayList<>(questVarsThisTick);
				values.add(closed.getVar());
				for (Integer value : values)
				{
					if (!((BasicQuestHelper) closed).getStepList().containsKey(value))
					{
						missing = value;
						break;
					}
				}
			}
			if (closed.isCompleted())
			{
				reason = "quest finished";
			}
			else if (missing != null)
			{
				reason = "no step for questvar " + missing;
			}
			else
			{
				reason = "closed by the player or another reason";
			}
		}
		catch (Exception ex)
		{
			reason = "reason unknown";
		}
		write("HELPER closed " + name + " at questvar=" + var + ": " + reason + " @" + location());
	}

	// The overlay can show other text than the sidebar: text of the conditional steps above the active step,
	// or setOverlayText. Build the real overlay once, off screen, and write its text when it differs from the sidebar's
	private void logOverlay(QuestHelperPlugin plugin, QuestHelper quest, QuestStep active)
	{
		String overlay = null;
		if (quest != null && quest.getCurrentStep() != null && active != null)
		{
			overlay = overlayText(plugin, quest.getCurrentStep());
			String sidebar = active.getText() == null ? "" : Text.removeTags(String.join(" ", active.getText())).replaceAll("\\s+", " ").trim();
			if (overlay != null && overlay.equals(sidebar))
			{
				overlay = null;
			}
		}
		if (overlay != null && !overlay.equals(lastOverlay))
		{
			write("OVERLAY " + overlay);
		}
		lastOverlay = overlay;
	}

	// The step text lines of the overlay, without its title (the quest name) and the requirement sections after it
	private static String overlayText(QuestHelperPlugin plugin, QuestStep step)
	{
		PanelComponent panel = new PanelComponent();
		try
		{
			step.makeOverlayHint(panel, plugin, new ArrayList<>(), new ArrayList<>());
		}
		catch (Exception ex)
		{
			return null;
		}
		List<String> lines = new ArrayList<>();
		List<LayoutableRenderableEntity> children = panel.getChildren();
		for (int i = 1; i < children.size(); i++)
		{
			if (!(children.get(i) instanceof LineComponent))
			{
				break;
			}
			Object left = readField(children.get(i), "left");
			String line = left == null ? "" : Text.removeTags(left.toString()).trim();
			if (OVERLAY_SECTIONS.contains(line))
			{
				break;
			}
			if (!line.isEmpty())
			{
				lines.add(line);
			}
		}
		return String.join(" ", lines).replaceAll("\\s+", " ");
	}

	// The helper's own state below the shown step: its quest var against the game's, and for each
	// conditional step whether it runs and which sub-step it has. Written only when something does not add up, and "ok" once afterwards
	private void logStepState(QuestHelper quest)
	{
		if (quest == null)
		{
			lastStepState = null;
			return;
		}
		Object helperVar = readField(quest, "var");
		String gameVar = safeVar(quest);
		boolean problem = helperVar != null && !String.valueOf(helperVar).equals(gameVar);
		StringBuilder chain = new StringBuilder();
		QuestStep s = quest.getCurrentStep();
		for (int depth = 0; s instanceof ConditionalStep && depth < 10; depth++)
		{
			Object started = readField(s, "started");
			Object current = readField(s, "currentStep");
			chain.append(s.getClass().getSimpleName()).append("[started=").append(started).append("] > ");
			if (!Boolean.TRUE.equals(started) || current == null)
			{
				problem = true;
			}
			s = current instanceof QuestStep ? (QuestStep) current : null;
		}
		if (s == null)
		{
			problem = true;
			chain.append("no step");
		}
		else
		{
			chain.append(s.getClass().getSimpleName()).append(": ").append(shortText(s));
		}
		String state = problem ? "helperVar=" + helperVar + " gameVar=" + gameVar + " " + chain : "ok";
		if (!state.equals(lastStepState))
		{
			if (lastStepState != null || problem)
			{
				write("STEPSTATE " + state + " @" + location());
			}
			lastStepState = state;
		}
	}

	private QuestHelperPlugin questHelperPlugin()
	{
		for (Plugin p : pluginManager.getPlugins())
		{
			if (p instanceof QuestHelperPlugin)
			{
				return (QuestHelperPlugin) p;
			}
		}
		return null;
	}

	private static String shortText(QuestStep step)
	{
		String text = step.getText() == null ? "?" : String.join(" ", step.getText());
		return text.length() > 80 ? text.substring(0, 80) + "..." : text;
	}

	// The same test the sidebar uses to highlight a step: a visible sidebar step that contains the active step
	private static boolean isInSidebar(QuestHelper quest, QuestStep active, Client client)
	{
		List<PanelDetails> panels;
		try
		{
			panels = quest.getPanels();
		}
		catch (Exception ex)
		{
			return true;
		}
		if (panels == null)
		{
			return true;
		}
		return panelsContain(panels, active, client);
	}

	private static boolean panelsContain(List<PanelDetails> panels, QuestStep active, Client client)
	{
		for (PanelDetails panel : panels)
		{
			if (panel == null || (panel.getHideCondition() != null && panel.getHideCondition().check(client)))
			{
				continue;
			}
			if (panel instanceof TopLevelPanelDetails && panelsContain(((TopLevelPanelDetails) panel).getPanelDetails(), active, client))
			{
				return true;
			}
			for (QuestStep sidebarStep : panel.getSteps())
			{
				if (sidebarStep != null
					&& (sidebarStep.getConditionToHide() == null || !sidebarStep.getConditionToHide().check(client))
					&& sidebarStep.containsSteps(active, new HashSet<>()))
				{
					return true;
				}
			}
		}
		return false;
	}

	// The game's own quest state (not started / in progress / finished); kept for the last quest after the helper closes
	private void logQuestState(QuestHelper quest)
	{
		if (quest != null && quest.getQuest() != null && quest.getQuest() != lastQuest)
		{
			lastQuest = quest.getQuest();
			lastQuestState = null;
		}
		if (lastQuest == null)
		{
			return;
		}
		QuestState state;
		try
		{
			state = lastQuest.getState(client);
		}
		catch (Exception ex)
		{
			return;
		}
		if (state != lastQuestState)
		{
			write("QUESTSTATE " + lastQuest.getName() + " " + lastQuestState + " -> " + state + (quest == null ? " (helper closed)" : ""));
			lastQuestState = state;
		}
	}

	// Quest Helper puts "[3] " in front of the option it highlights
	private static String stripHint(String option)
	{
		return option.replaceFirst("^\\[\\d\\] ", "");
	}

	private static QuestStep activeStep(QuestHelper quest)
	{
		return quest == null || quest.getCurrentStep() == null ? null : quest.getCurrentStep().getActiveStep();
	}

	// What the active step highlights and which of its requirements are met, written when it changes
	private void logActiveStepState(QuestStep step)
	{
		String highlight = null;
		String positions = "";
		String requirements = null;
		if (step instanceof NpcStep)
		{
			List<Integer> ids = new ArrayList<>();
			ids.add((Integer) readField(step, "npcID"));
			Object alternates = readField(step, "alternateNpcIDs");
			if (alternates instanceof Collection)
			{
				for (Object id : (Collection<?>) alternates)
				{
					ids.add((Integer) id);
				}
			}
			List<String> found = new ArrayList<>();
			Object npcs = readField(step, "npcs");
			if (npcs instanceof Collection)
			{
				for (Object o : (Collection<?>) npcs)
				{
					NPC npc = (NPC) o;
					found.add(npc.getId() + "@" + point(npc));
				}
			}
			// Positions are written along, but NPCs walking around is not a change
			highlight = "npc " + names(ids, npcNames) + " found=" + found.size();
			positions = " " + found;
		}
		else if (step instanceof ObjectStep)
		{
			List<Integer> ids = new ArrayList<>();
			ids.add((Integer) readField(step, "objectID"));
			Object alternates = readField(step, "alternateObjectIDs");
			if (alternates instanceof Collection)
			{
				for (Object id : (Collection<?>) alternates)
				{
					ids.add((Integer) id);
				}
			}
			Object objects = readField(step, "objects");
			int found = objects instanceof Collection ? ((Collection<?>) objects).size() : -1;
			highlight = "object " + names(ids, objectNames) + " found=" + found;
		}
		if (step instanceof DetailedQuestStep)
		{
			List<String> reqs = new ArrayList<>();
			for (Requirement r : ((DetailedQuestStep) step).getRequirements())
			{
				boolean ok;
				try
				{
					ok = r.check(client);
				}
				catch (Exception ex)
				{
					continue;
				}
				reqs.add(r.getDisplayText() + "=" + (ok ? "ok" : "missing"));
			}
			requirements = reqs.isEmpty() ? null : String.join(", ", reqs);
		}
		if (highlight != null && !highlight.equals(lastHighlight))
		{
			write("HIGHLIGHT " + highlight + positions);
		}
		lastHighlight = highlight;
		if (requirements != null && !requirements.equals(lastRequirements))
		{
			write("REQ " + requirements);
		}
		lastRequirements = requirements;
	}

	private static String names(List<Integer> ids, Map<Integer, String> names)
	{
		List<String> out = new ArrayList<>();
		for (Integer id : ids)
		{
			if (id != null && id != -1)
			{
				out.add(id + " " + names.getOrDefault(id, "?"));
			}
		}
		return out.toString();
	}

	// The steps keep their targets in non-public fields, so read them by name
	private static Object readField(Object obj, String name)
	{
		for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass())
		{
			try
			{
				Field f = c.getDeclaredField(name);
				f.setAccessible(true);
				return f.get(obj);
			}
			catch (NoSuchFieldException ignored)
			{
			}
			catch (IllegalAccessException ex)
			{
				return null;
			}
		}
		return null;
	}

	private static String safeVar(QuestHelper quest)
	{
		try
		{
			return String.valueOf(quest.getVar());
		}
		catch (Exception ex)
		{
			return "?";
		}
	}
}
