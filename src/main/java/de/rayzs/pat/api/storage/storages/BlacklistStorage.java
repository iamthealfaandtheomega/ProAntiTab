package de.rayzs.pat.api.storage.storages;

import de.rayzs.pat.utils.StringUtils;
import de.rayzs.pat.api.storage.*;

import java.io.Serializable;
import java.util.*;

public class BlacklistStorage extends StorageTemplate implements Serializable {

    private List<String> commands = new ArrayList<>();
    private List<String> hiddenCommands = new ArrayList<>();

    // Precomputed O(1) membership caches. Rebuilt via rebuildLookups() (atomic swap of fresh
    // sets) so concurrent readers always see a complete set. transient: caches, not serialized,
    // always rebuilt on load(). volatile: publish the new set to all threads on the hot path.
    private transient volatile Set<String> rawLookup = new HashSet<>(), firstArgLookup = new HashSet<>();
    private transient volatile boolean lookupCaseSensitive = false;
    // Dirty flag: defer the O(n) rebuild until the next isListed() call so bulk add()/remove()
    // loops cost O(1) per mutation instead of O(n).
    private transient volatile boolean lookupDirty = true;

    public BlacklistStorage(String navigatePath) {
        super(Storage.Files.STORAGE, navigatePath);
    }

    public boolean isListed(String command) {
        return isListed(command, false);
    }

    public boolean isListed(String command, boolean ignoreColons) {
        final boolean caseSensitive = Storage.ConfigSections.Settings.BASE_COMMAND_CASE_SENSITIVE.ENABLED;
        final boolean turn = Storage.ConfigSections.Settings.TURN_BLACKLIST_TO_WHITELIST.ENABLED;

        if (commands == null || command.isEmpty()) {
            return false;
        }

        // The colon-stripping path is only used by the proxy loaders and is rare; keep the
        // original linear scan there to preserve its exact behavior.
        if (ignoreColons) {
            return isListedByScan(command, caseSensitive, turn);
        }

        // Rebuild lazily if the case-sensitivity toggle changed at runtime or the cache is dirty.
        if (lookupDirty || caseSensitive != lookupCaseSensitive) {
            rebuildLookups();
            lookupDirty = false;
        }

        boolean isNegated = Storage.Blacklist.BlockTypeFetcher.isNegated(command);
        // First-arg stripping is applied to BOTH the query and every stored entry whenever
        // (!isNegated == turn); otherwise both sides are compared verbatim.
        boolean normalize = !isNegated == turn;
        if (normalize) {
            command = StringUtils.getFirstArg(command);
        }
        if (!caseSensitive) {
            command = command.toLowerCase(Locale.ROOT);
        }

        return (normalize ? firstArgLookup : rawLookup).contains(command);
    }

    /** O(n) scan used by the proxy (ignoreColons=true) path only. */
    private boolean isListedByScan(String command, boolean caseSensitive, boolean turn) {
        synchronized (this) { // guard hiddenCommands iteration vs concurrent add/remove/clear
            boolean isNegated = Storage.Blacklist.BlockTypeFetcher.isNegated(command);

            // Normalize the query ONCE before the loop (was redundantly re-applied per iteration).
            if (!isNegated == turn) {
                command = StringUtils.getFirstArg(command);
            }
            if (command.contains(":"))
                command = command.substring(command.indexOf(':'));

            for (String listedCommand : hiddenCommands) {
                if (listedCommand == null)
                    continue;

                if (!isNegated == turn) {
                    listedCommand = StringUtils.getFirstArg(listedCommand);
                }

                if (caseSensitive && listedCommand.equals(command)) {
                    return true;
                } else if (!caseSensitive && listedCommand.equalsIgnoreCase(command)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Precomputes O(1) membership sets (raw + first-arg-normalized) from hiddenCommands. */
    private void rebuildLookups() {
        synchronized (this) { // guard hiddenCommands iteration vs concurrent add/remove/clear
            boolean cs = Storage.ConfigSections.Settings.BASE_COMMAND_CASE_SENSITIVE.ENABLED;
        // Build into local sets first, then assign atomically. If we assigned the fields to empty
        // sets up front, a concurrent isListed() could read a half-built set and wrongly report a
        // blacklisted command as allowed (security bypass window). volatile publish = readers see
        // either the old complete set or the new complete set, never a partial one.
        Set<String> newRawLookup = new HashSet<>();
        Set<String> newFirstArgLookup = new HashSet<>();
        if (hiddenCommands != null) {
            for (String hc : hiddenCommands) {
                if (hc == null)
                    continue;

                newRawLookup.add(cs ? hc : hc.toLowerCase(Locale.ROOT));
                String firstArg = StringUtils.getFirstArg(hc);
                if (firstArg == null)
                    continue; // null first-arg would otherwise pollute the set (and NPE on toLowerCase)
                newFirstArgLookup.add(cs ? firstArg : firstArg.toLowerCase(Locale.ROOT));
            }
        }
            this.rawLookup = newRawLookup;
            this.firstArgLookup = newFirstArgLookup;
            this.lookupCaseSensitive = cs;
        }
    }

    public void setList(List<String> commands) {
        this.commands = commands;
    }

    public BlacklistStorage add(String command) {
        synchronized (this) {
            if (!commands.contains(command)) {
                commands.add(command);
                hiddenCommands.add(command);
                markDirty();
            }
        }

        return this;
    }

    public BlacklistStorage remove(String command) {
        synchronized (this) {
            commands.remove(command);
            hiddenCommands.remove(command);
            markDirty();
        }
        return this;
    }

    private void markDirty() {
        this.lookupDirty = true;
    }

    public BlacklistStorage clear() {
        synchronized (this) {
            commands.clear();
            hiddenCommands.clear(); // lookup source must be cleared too, or cache stays stale
            markDirty();
        }
        return this;
    }

    public List<String> getCommands() {
        return commands;
    }

    public List<String> getHiddenCommands() {
        return hiddenCommands;
    }

    @Override
    public void save() {
        getConfig().setAndSave(getNavigatePath(), commands);
    }

    @Override
    public void load() {
        getConfig().reload();

        commands = (ArrayList<String>) getConfig().getOrSet(getNavigatePath(), commands);

        final List<String> tmpCommands = commands != null ? new ArrayList<>(commands) : new ArrayList<>();
        final Set<String> pluginListCommands = new HashSet<>(), negatedPluginListCommands = new HashSet<>();

        final String pluginCommandPrefix = "plugin=";
        final String negatedPluginCommandPrefix = Storage.Blacklist.BlockType.NEGATE + pluginCommandPrefix;

        for (String command : tmpCommands) {
            if (command.startsWith(pluginCommandPrefix)) {
                pluginListCommands.add(command);
            }

            if (command.startsWith(negatedPluginCommandPrefix)) {
                negatedPluginListCommands.add(command);
            }
        }

        tmpCommands.removeAll(pluginListCommands);
        tmpCommands.removeAll(negatedPluginListCommands);

        for (String negatedPluginCommand : negatedPluginListCommands) {
            negatedPluginCommand = negatedPluginCommand.substring(negatedPluginCommandPrefix.length());

            List<String> pluginCommands = Storage.getLoader().getPluginCommands(negatedPluginCommand, false);

            for (String pluginCommand : pluginCommands) {
                tmpCommands.remove(pluginCommand);

                tmpCommands.add(Storage.Blacklist.BlockType.NEGATE + pluginCommand);
            }
        }

        for (String pluginListCommand : pluginListCommands) {
            pluginListCommand = pluginListCommand.substring(pluginCommandPrefix.length());

            List<String> pluginCommands = Storage.getLoader().getPluginCommands(pluginListCommand, false);

            for (String pluginCommand : pluginCommands) {
                final String negated = Storage.Blacklist.BlockType.NEGATE + pluginCommand;

                if (!commands.contains(negated) && !tmpCommands.contains(negated)) {
                    tmpCommands.add(pluginCommand);
                }
            }
        }

        hiddenCommands = tmpCommands;
        rebuildLookups();
    }
}
