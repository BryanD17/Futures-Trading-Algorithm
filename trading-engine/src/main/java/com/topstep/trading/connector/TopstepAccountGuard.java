package com.topstep.trading.connector;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * V7 rule H5: which TopstepX account LIVE may trade. Decides only from what
 * {@code /api/Account/search} returned, and refuses when that is not proof.
 *
 * <ul>
 *   <li>{@code topstep.allowedAccounts=PRACTICE} (default): the account NAME
 *       identifies a practice account (API names look like
 *       {@code PRAC-V2-...}) AND {@code simulated=true}.</li>
 *   <li>{@code SIMULATED}: any account with {@code simulated=true}, so also
 *       Trading Combine and Express Funded.</li>
 *   <li>{@code simulated=false} (real money) is always refused, whatever the
 *       configuration says: Topstep does not allow the API on Live Funded
 *       accounts (rule H6). The old {@code topstep.allowNonSimulated} key is ignored.</li>
 * </ul>
 * V8: the policy comes through {@code AccountAccess}, so the dashboard's account-access switch can narrow it at once
 * (and widen it only at the next start); {@link #require} runs once per configured account id
 * ({@code TopstepConnector.verifyAccounts}).
 */
final class TopstepAccountGuard {

    /** PRAC or PRACTICE as a whole word: "PRAC-V2-1-2", "PRACTICE", not "SPRACK". */
    private static final Pattern PRACTICE_NAME =
            Pattern.compile("(^|[^A-Z])PRAC(TICE)?([^A-Z]|$)", Pattern.CASE_INSENSITIVE);

    private TopstepAccountGuard() { }

    /**
     * V8 (spec 2.5): the policy in force. {@code accounts.json} may narrow {@code topstep.allowedAccounts} at once or
     * widen it at the next start ({@link com.topstep.trading.fleet.AccountAccess}); {@code simulated=false} is refused
     * below whatever it says.
     */
    private static String policy() {
        return com.topstep.trading.fleet.AccountAccess.effective();
    }

    static String describePolicy() {
        return "topstep.allowedAccounts=" + policy();
    }

    /** Practice by name AND confirmed simulated. */
    static boolean isPractice(JsonNode account) {
        return PRACTICE_NAME.matcher(account.path("name").asText("")).find() && account.path("simulated").asBoolean(false);
    }

    /** Throws unless the API proves that this account may be traded. */
    static void require(JsonNode account) throws IOException {
        String name = account.path("name").asText("");
        String policy = policy();
        if (!policy.equals("PRACTICE") && !policy.equals("SIMULATED")) {
            throw refuse(name, "topstep.allowedAccounts=" + policy + " is not PRACTICE or SIMULATED");
        }
        if (!account.path("canTrade").isBoolean() || !account.path("canTrade").booleanValue()) {
            throw refuse(name, "TopstepX does not report it as tradeable (canTrade=" + account.path("canTrade") + ")");
        }
        if (policy.equals("PRACTICE") && !PRACTICE_NAME.matcher(name).find()) {
            throw refuse(name, "it is not a practice account and topstep.allowedAccounts=PRACTICE. "
                    + "Put your practice account (its name starts with PRAC) in accountId; "
                    + "topstep.allowedAccounts=SIMULATED would also allow Combine / Express Funded accounts");
        }
        JsonNode simulated = account.path("simulated");
        if (simulated.isBoolean() && simulated.booleanValue()) {
            return;
        }
        if (!simulated.isBoolean()) {
            throw refuse(name, "TopstepX did not say whether it is simulated, so it cannot be proven safe");
        }
        throw refuse(name, "it is NOT simulated (real money). Topstep does not allow API trading on Live Funded "
                + "accounts (https://help.topstep.com/en/articles/11187768-topstepx-api-access)");
    }

    private static IOException refuse(String name, String why) {
        return new IOException("ACCOUNT REFUSED '" + name + "': " + why + ". Refusing to trade it.");
    }
}
