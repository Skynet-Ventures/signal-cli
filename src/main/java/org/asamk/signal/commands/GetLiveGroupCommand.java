package org.asamk.signal.commands;

import net.sourceforge.argparse4j.inf.Namespace;
import net.sourceforge.argparse4j.inf.Subparser;

import org.asamk.signal.commands.exceptions.CommandException;
import org.asamk.signal.commands.exceptions.IOErrorException;
import org.asamk.signal.commands.exceptions.RateLimitErrorException;
import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.GroupIdV2;
import org.asamk.signal.manager.api.GroupNotFoundException;
import org.asamk.signal.manager.api.LiveGroup;
import org.asamk.signal.manager.api.ProofRequiredException;
import org.asamk.signal.manager.api.RateLimitException;
import org.asamk.signal.output.JsonWriter;
import org.asamk.signal.output.OutputWriter;
import org.asamk.signal.output.PlainTextWriter;
import org.asamk.signal.util.CommandUtil;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

public class GetLiveGroupCommand implements JsonRpcLocalCommand {

    @Override
    public String getName() {
        return "getLiveGroup";
    }

    @Override
    public void attachToSubparser(final Subparser subparser) {
        subparser.help("Get the current group members from the server, fails if the server state can't be retrieved.");
        subparser.addArgument("-g", "--group-id").required(true).help("Specify the group ID (only group v2).");
    }

    @Override
    public void handleCommand(
            final Namespace ns,
            final Manager m,
            final OutputWriter outputWriter
    ) throws CommandException {
        if (!(CommandUtil.getGroupId(ns.getString("group-id")) instanceof GroupIdV2 groupId)) {
            throw new UserErrorException("Invalid group id: a group v2 id is required");
        }

        final var group = getLiveGroup(m, groupId);
        switch (outputWriter) {
            case JsonWriter writer -> {
                final var result = new LinkedHashMap<String, Object>();
                result.put("groupId", group.groupId().toBase64());
                result.put("isMember", group.isMember());
                if (group.isMember()) {
                    result.put("revision", group.revision());
                    result.put("title", group.title());
                }
                result.put("members", group.members());
                result.put("admins", group.admins());
                writer.write(result);
            }
            case PlainTextWriter writer -> writer.println("Id: {} Name: {} Active: {} Revision: {} Members: {} Admins: {}",
                    group.groupId().toBase64(),
                    group.title(),
                    group.isMember(),
                    group.revision(),
                    group.members(),
                    group.admins());
        }
    }

    private static LiveGroup getLiveGroup(final Manager m, final GroupIdV2 groupId) throws CommandException {
        try {
            return m.getLiveGroup(groupId);
        } catch (GroupNotFoundException e) {
            throw new UserErrorException(e.getMessage(), e);
        } catch (ProofRequiredException e) {
            final var message = "CAPTCHA proof required for getting group \"%s\", available options \"%s\" with challenge token \"%s\", or wait \"%d\" seconds.".formatted(
                    groupId.toBase64(),
                    e.getOptions().stream().map(Enum::toString).sorted().collect(Collectors.joining(", ")),
                    e.getToken(),
                    Math.ceilDiv(e.getRetryAfterMilliseconds(), 1000L));
            throw new RateLimitErrorException(message, new RateLimitException(e.getRetryAfterMilliseconds()));
        } catch (RateLimitException e) {
            throw new RateLimitErrorException(CommandUtil.getRateLimitMessage(e), e);
        } catch (IOException e) {
            throw new IOErrorException("Failed to get live group: "
                    + e.getMessage()
                    + " ("
                    + e.getClass().getSimpleName()
                    + ")", e);
        }
    }
}
