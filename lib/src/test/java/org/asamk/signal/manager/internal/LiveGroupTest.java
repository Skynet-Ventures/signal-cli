package org.asamk.signal.manager.internal;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.GroupIdV2;
import org.asamk.signal.manager.api.LiveGroup;
import org.asamk.signal.manager.api.ProofRequiredException;
import org.asamk.signal.manager.api.RateLimitException;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.config.ServiceConfig;
import org.asamk.signal.manager.groups.GroupUtils;
import org.asamk.signal.manager.helper.Context;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.storage.groups.GroupInfoV2;
import org.asamk.signal.manager.util.KeyUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.signal.core.models.ServiceId.ACI;
import org.signal.core.models.ServiceId.PNI;
import org.signal.libsignal.zkgroup.InvalidInputException;
import org.signal.libsignal.zkgroup.VerificationFailedException;
import org.signal.libsignal.zkgroup.auth.AuthCredentialWithPniResponse;
import org.signal.libsignal.zkgroup.groups.GroupSecretParams;
import org.signal.network.exceptions.NonSuccessfulResponseCodeException;
import org.signal.storageservice.storage.protos.groups.Member;
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroup;
import org.signal.storageservice.storage.protos.groups.local.DecryptedMember;
import org.whispersystems.signalservice.api.groupsv2.DecryptedGroupResponse;
import org.whispersystems.signalservice.api.groupsv2.GroupsV2Api;
import org.whispersystems.signalservice.api.groupsv2.GroupsV2AuthorizationString;
import org.whispersystems.signalservice.api.groupsv2.InvalidGroupStateException;
import org.whispersystems.signalservice.internal.push.ProofRequiredResponse;
import org.whispersystems.signalservice.internal.push.exceptions.GroupNotFoundException;
import org.whispersystems.signalservice.internal.push.exceptions.NotInGroupException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import okio.ByteString;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveGroupTest {

    private static final ACI SELF = ACI.parseOrThrow("aaaaaaaa-1111-4111-8111-111111111111");
    private static final ACI OTHER = ACI.parseOrThrow("bbbbbbbb-2222-4222-8222-222222222222");
    private static final ByteString PNI_BYTES = PNI.parseOrThrow("PNI:cccccccc-3333-4333-8333-333333333333")
            .toByteString();

    private final GroupSecretParams groupSecretParams = GroupSecretParams.generate();
    private final GroupIdV2 groupId = GroupUtils.getGroupIdV2(groupSecretParams);
    // The cached state still has self and the other member, with an outdated revision and title
    private final DecryptedGroup cachedGroup = group(3, "cached", member(SELF), member(OTHER));

    private Exception credentialsFailure;
    private Exception groupFailure;
    private DecryptedGroup serverGroup;

    @TempDir
    Path directory;
    private SignalAccount account;
    private Context context;

    @BeforeEach
    void setUp() throws Exception {
        account = SignalAccount.createLinkedAccount(directory.toFile(),
                "account",
                ServiceEnvironment.STAGING,
                Settings.DEFAULT);
        account.setProvisioningData(null,
                SELF,
                null,
                "test-password",
                new byte[]{1},
                KeyUtils.generateIdentityKeyPair(),
                null,
                KeyUtils.createProfileKey(),
                null,
                new byte[32],
                null);
        final var groupsV2Api = new FakeGroupsV2Api();
        // There is no avatar store, so an attempt to download the avatar fails the test
        context = new Context(account, null, new SignalDependencies(ServiceConfig.getServiceEnvironmentConfig(
                ServiceEnvironment.STAGING,
                "test"), "test", null, null, 1, null, null) {
            @Override
            public GroupsV2Api getGroupsV2Api() {
                return groupsV2Api;
            }
        }, null, null, null);

        final var groupInfo = new GroupInfoV2(groupId,
                groupSecretParams.getMasterKey(),
                account.getRecipientResolver());
        groupInfo.setGroup(cachedGroup);
        account.getGroupStore().updateGroup(groupInfo);
    }

    @AfterEach
    void tearDown() {
        context.close();
        account.close();
    }

    @Test
    void returnsAndStoresServerState() throws Exception {
        final var profileKey = KeyUtils.createProfileKey();
        serverGroup = group(7,
                "live",
                member(OTHER).newBuilder()
                        .role(Member.Role.ADMINISTRATOR)
                        .profileKey(ByteString.of(profileKey.serialize()))
                        .build(),
                member(SELF)).newBuilder().avatar("groups/avatar").build();

        assertEquals(new LiveGroup(groupId,
                true,
                7,
                "live",
                List.of(OTHER.toString(), SELF.toString()),
                List.of(OTHER.toString())), getLiveGroup());
        assertEquals(serverGroup, storedGroup().getGroup());
        assertEquals(profileKey,
                account.getProfileStore().getProfileKey(account.getRecipientResolver().resolveRecipient(OTHER)));
    }

    @ParameterizedTest
    @MethodSource("invalidAcis")
    void keepsEntryForMemberWithoutValidAci(final ByteString aciBytes) throws Exception {
        final var invalid = new DecryptedMember.Builder().aciBytes(aciBytes)
                .pniBytes(PNI_BYTES)
                .role(Member.Role.ADMINISTRATOR)
                .build();
        serverGroup = group(7, "live", member(SELF), invalid, member(OTHER));

        final var result = getLiveGroup();

        assertTrue(result.isMember());
        assertEquals(List.of(SELF.toString(), "", OTHER.toString()), result.members());
        assertEquals(List.of(""), result.admins());
        assertEquals(serverGroup, storedGroup().getGroup());
    }

    private static Stream<ByteString> invalidAcis() {
        return Stream.of(ByteString.EMPTY, PNI_BYTES, ByteString.of((byte) 1, (byte) 2), ACI.UNKNOWN.toByteString());
    }

    @Test
    void isNotMemberIfServerStateLacksSelf() throws Exception {
        serverGroup = group(7, "live", member(OTHER));

        assertEquals(LiveGroup.notMember(groupId), getLiveGroup());
        assertFalse(storedGroup().isMember(account.getSelfRecipientId()));
    }

    @Test
    void failsIfOwnMembershipIsUnclear() {
        serverGroup = group(7, "live", member(OTHER), new DecryptedMember.Builder().build());

        assertThrows(IOException.class, this::getLiveGroup);
        assertCacheUntouched();
    }

    @ParameterizedTest
    @MethodSource("notMemberFailures")
    void isNotMemberIfServerDeniesAccess(final Exception failure) throws Exception {
        groupFailure = failure;

        assertEquals(LiveGroup.notMember(groupId), getLiveGroup());
        assertTrue(storedGroup().isPermissionDenied());
    }

    private static Stream<Exception> notMemberFailures() {
        return Stream.of(new NotInGroupException(), new NonSuccessfulResponseCodeException(403));
    }

    @Test
    void deniedCredentialsAreNotALostMembership() {
        credentialsFailure = new NonSuccessfulResponseCodeException(403);

        assertThrows(NonSuccessfulResponseCodeException.class, this::getLiveGroup);
        assertCacheUntouched();
    }

    @Test
    void proofRequiredKeepsChallenge() {
        groupFailure = new org.whispersystems.signalservice.api.push.exceptions.ProofRequiredException(new ProofRequiredResponse(
                "challenge-token",
                List.of("captcha")), 60);

        final var error = assertThrows(ProofRequiredException.class, this::getLiveGroup);

        assertEquals("challenge-token", error.getToken());
        assertEquals(Set.of(ProofRequiredException.Option.CAPTCHA), error.getOptions());
        assertEquals(60_000, error.getRetryAfterMilliseconds());
        assertCacheUntouched();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void untypedProofRequiredIsNamedInError(final boolean forCredentials) {
        setFailure(new NonSuccessfulResponseCodeException(428), forCredentials);

        final var error = assertThrows(IOException.class, this::getLiveGroup);

        assertTrue(error.getMessage().startsWith("Proof required (HTTP 428)"));
        assertCacheUntouched();
    }

    @Test
    void rateLimitKeepsRetryAfter() {
        groupFailure = new org.whispersystems.signalservice.api.push.exceptions.RateLimitException(429,
                "Rate limit",
                Optional.of(5000L));

        assertEquals(5000L,
                assertThrows(RateLimitException.class, this::getLiveGroup).getRetryAfterMilliseconds());
        assertCacheUntouched();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void untypedRateLimitIsRateLimit(final boolean forCredentials) {
        setFailure(new NonSuccessfulResponseCodeException(429), forCredentials);

        assertNull(assertThrows(RateLimitException.class, this::getLiveGroup).getRetryAfterMilliseconds());
        assertCacheUntouched();
    }

    @ParameterizedTest
    @MethodSource("otherFailures")
    void otherFailuresAreThrown(final Exception failure) {
        groupFailure = failure;

        assertThrows(IOException.class, this::getLiveGroup);
        assertCacheUntouched();
    }

    private static Stream<Exception> otherFailures() throws Exception {
        final var invalidGroupState = InvalidGroupStateException.class.getDeclaredConstructor();
        invalidGroupState.setAccessible(true);
        return Stream.of(new SocketTimeoutException("timeout"),
                new NonSuccessfulResponseCodeException(500),
                new GroupNotFoundException(),
                new VerificationFailedException(),
                invalidGroupState.newInstance(),
                new InvalidInputException("invalid"));
    }

    @Test
    void unknownGroupIsNotFound() {
        final var unknownId = GroupUtils.getGroupIdV2(GroupSecretParams.generate());

        assertThrows(org.asamk.signal.manager.api.GroupNotFoundException.class,
                () -> context.getGroupHelper().getLiveGroup(unknownId));
    }

    private LiveGroup getLiveGroup() throws Exception {
        return context.getGroupHelper().getLiveGroup(groupId);
    }

    private void setFailure(final Exception failure, final boolean forCredentials) {
        if (forCredentials) {
            credentialsFailure = failure;
        } else {
            groupFailure = failure;
        }
    }

    private GroupInfoV2 storedGroup() {
        return (GroupInfoV2) account.getGroupStore().getGroup(groupId);
    }

    private void assertCacheUntouched() {
        assertEquals(cachedGroup, storedGroup().getGroup());
        assertFalse(storedGroup().isPermissionDenied());
    }

    private static DecryptedMember member(final ACI aci) {
        return new DecryptedMember.Builder().aciBytes(aci.toByteString()).role(Member.Role.DEFAULT).build();
    }

    private static DecryptedGroup group(final int revision, final String title, final DecryptedMember... members) {
        return new DecryptedGroup.Builder().revision(revision).title(title).members(List.of(members)).build();
    }

    private class FakeGroupsV2Api extends GroupsV2Api {

        FakeGroupsV2Api() {
            super(null, null, null);
        }

        @Override
        public CredentialResponseMaps getCredentials(final long todaySeconds) throws IOException {
            if (credentialsFailure != null) {
                throw (IOException) credentialsFailure;
            }
            return new CredentialResponseMaps(Map.of(), Map.of());
        }

        @Override
        public GroupsV2AuthorizationString getGroupsV2AuthorizationString(
                final ACI self,
                final PNI pni,
                final byte[] salt,
                final long redemptionTimeSeconds,
                final GroupSecretParams groupSecretParams,
                final AuthCredentialWithPniResponse authCredentialWithPniResponse
        ) {
            return null;
        }

        @Override
        public DecryptedGroupResponse getGroup(
                final GroupSecretParams groupSecretParams,
                final GroupsV2AuthorizationString authorization
        ) throws IOException, InvalidGroupStateException, VerificationFailedException, InvalidInputException {
            switch (groupFailure) {
                case null -> {
                    return new DecryptedGroupResponse(serverGroup, null);
                }
                case IOException e -> throw e;
                case InvalidGroupStateException e -> throw e;
                case VerificationFailedException e -> throw e;
                case InvalidInputException e -> throw e;
                default -> throw new AssertionError(groupFailure);
            }
        }
    }
}
