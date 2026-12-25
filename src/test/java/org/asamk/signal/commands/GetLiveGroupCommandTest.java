package org.asamk.signal.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.asamk.signal.jsonrpc.JsonRpcException;
import org.asamk.signal.jsonrpc.JsonRpcResponse;
import org.asamk.signal.jsonrpc.SignalJsonRpcCommandHandler;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.GroupId;
import org.asamk.signal.manager.api.GroupIdV2;
import org.asamk.signal.manager.api.GroupNotFoundException;
import org.asamk.signal.manager.api.LiveGroup;
import org.asamk.signal.manager.api.ProofRequiredException;
import org.asamk.signal.manager.api.RateLimitException;
import org.asamk.signal.testutil.ManagerMock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GetLiveGroupCommandTest {

    private static final GroupIdV2 GROUP_ID = GroupId.v2(new byte[32]);
    private static final String ACI = "aaaaaaaa-1111-4111-8111-111111111111";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void isRegistered() {
        assertInstanceOf(GetLiveGroupCommand.class, Commands.getCommand("getLiveGroup"));
        assertInstanceOf(ListGroupsCommand.class, Commands.getCommand("listGroups"));
    }

    @Test
    void returnsLiveGroup() throws Exception {
        final var group = new LiveGroup(GROUP_ID, true, 7, "live", List.of(ACI, ""), List.of(ACI));

        assertEquals(objectMapper.readTree("""
                {"groupId":"%s","isMember":true,"revision":7,"title":"live","members":["%s",""],"admins":["%s"]}
                """.formatted(GROUP_ID.toBase64(), ACI, ACI)), call(GROUP_ID.toBase64(), group));
    }

    @Test
    void returnsEmptyListsIfNotMember() throws Exception {
        assertEquals(objectMapper.readTree("""
                {"groupId":"%s","isMember":false,"members":[],"admins":[]}
                """.formatted(GROUP_ID.toBase64())), call(GROUP_ID.toBase64(), LiveGroup.notMember(GROUP_ID)));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void mapsFailureToErrorCode(final Exception failure, final int code, final String message) {
        final var error = callForError(GROUP_ID.toBase64(), failure);

        assertEquals(code, error.getCode());
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    private static Stream<Arguments> failures() {
        return Stream.of(Arguments.of(new GroupNotFoundException(GROUP_ID), -1, "Group not found"),
                Arguments.of(new IOException("StatusCode: 500"), -3, "StatusCode: 500 (IOException)"),
                Arguments.of(new RateLimitException(5000L), -5, "Rate limit reached"),
                Arguments.of(new RateLimitException(null), -5, "Rate limit reached"),
                Arguments.of(new ProofRequiredException("challenge-token",
                                Set.of(ProofRequiredException.Option.CAPTCHA, ProofRequiredException.Option.PUSH_CHALLENGE),
                                60_000),
                        -5,
                        "CAPTCHA proof required for getting group \"%s\", available options \"CAPTCHA, PUSH_CHALLENGE\" with challenge token \"challenge-token\", or wait \"60\" seconds.".formatted(
                                GROUP_ID.toBase64())));
    }

    @Test
    void rejectsInvalidGroupIds() {
        for (final var groupId : new String[]{GroupId.v1(new byte[16]).toBase64(), "not base64!", "AAAA", "", null}) {
            assertEquals(-1, callForError(groupId, new AssertionError("must not be called")).getCode());
        }
    }

    private JsonRpcResponse.Error callForError(final String groupId, final Throwable failure) {
        return assertThrows(JsonRpcException.class, () -> call(groupId, failure)).getError();
    }

    private JsonNode call(final String groupId, final Object result) throws JsonRpcException {
        final var delegate = ManagerMock.create("+15551234567");
        final var manager = (Manager) Proxy.newProxyInstance(Manager.class.getClassLoader(),
                new Class<?>[]{Manager.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("getLiveGroup")) {
                        return method.invoke(delegate, args);
                    }
                    assertEquals(GROUP_ID, args[0]);
                    if (result instanceof Throwable failure) {
                        throw failure;
                    }
                    return result;
                });
        return new SignalJsonRpcCommandHandler(manager, Commands::getCommand).handleRequest(objectMapper,
                "getLiveGroup",
                objectMapper.createObjectNode().put("groupId", groupId));
    }
}
