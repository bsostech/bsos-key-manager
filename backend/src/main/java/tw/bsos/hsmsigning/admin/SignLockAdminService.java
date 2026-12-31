package tw.bsos.hsmsigning.admin;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.AddressRow;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.InstitutionRow;
import tw.bsos.hsmsigning.api.Ids;
import tw.bsos.hsmsigning.change.PendingChangeStore;
import tw.bsos.hsmsigning.change.PendingChangeStore.Change;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.db.RowLockTimeoutException;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailService.Fact;
import tw.bsos.hsmsigning.mail.SecurityEvent;
import tw.bsos.hsmsigning.signlock.SignLockStore;
import tw.bsos.hsmsigning.signlock.SignLockStore.Key;
import tw.bsos.hsmsigning.signlock.SignLockStore.Lock;

/**
 * 後台「簽核鎖」設定：新增、移除簽核鎖位址，開啟或關閉簽核鎖。要求簽核鎖時，登記的（未移除的）位址每一個都要簽。
 * 設定掛在客戶目前的簽名地址上，只在後台由人工操作；三個操作都要再輸入密碼，寫操作紀錄並在同一個交易產生「簽核鎖設定變更」通知信。
 * 會放寬把關的兩個（移除位址、關閉）走冷卻期：當下只登記待生效的變更、寄「待生效變更通知」，生效時才產生「簽核鎖設定變更」。
 * 做法與其他客戶操作相同：輸入檢查 → 密碼閘門（在開交易之前，見 {@link AdminGate}）→ 一個交易：鎖客戶列、重讀再判斷、改資料、寫紀錄、產生信。
 * 回應是操作後的完整客戶詳情。
 */
@Service
public class SignLockAdminService {
    static final String BINDING_HEADER = "Key Manager sign-lock binding";
    static final int NOTE_MAX = 40;
    private static final int CHALLENGE_MAX = 400;
    private static final Pattern LOCK_ADDRESS = Pattern.compile("^0x[0-9a-fA-F]{40}$");
    private static final Pattern NONCE = Pattern.compile("^Nonce: [0-9a-f]{16}$");
    private static final Pattern SIGNATURE = Pattern.compile("^0x[0-9a-fA-F]{130}$");

    private final InstitutionAdminStore store;
    private final InstitutionAdminService institutions;
    private final SignLockStore signLocks;
    private final AdminStore adminStore;
    private final AdminGate gate;
    private final MailService mail;
    private final PendingChangeService pendingChanges;
    private final InstitutionLock lock;
    private final Clock clock;
    private final TransactionTemplate tx;

    SignLockAdminService(InstitutionAdminStore store, InstitutionAdminService institutions, SignLockStore signLocks, AdminStore adminStore, AdminGate gate,
                         MailService mail, PendingChangeService pendingChanges, InstitutionLock lock, Clock clock, TransactionTemplate tx) {
        this.store = store;
        this.institutions = institutions;
        this.signLocks = signLocks;
        this.adminStore = adminStore;
        this.gate = gate;
        this.mail = mail;
        this.pendingChanges = pendingChanges;
        this.lock = lock;
        this.clock = clock;
        this.tx = tx;
    }

    /**
     * 新增簽核鎖位址：持有人以該位址對綁定文字的 EIP-191 簽名證明位址正確、確實有人持有。
     * 綁定文字由後台畫面產生，後端只驗格式與欄位（不另外發 challenge，也沒有期限）；同一段綁定文字在同一個簽名地址底下只能用一次。
     * 最多 {@link SignLockStore#MAX_KEYS} 個。要求簽核鎖時新增的位址立即生效：之後的每一筆簽名也要它簽。
     */
    public Map<String, Object> addKey(Principal p, String id, String password, String lockAddressIn, String noteIn, String challenge, String signature) {
        InstitutionRow before = require(id);
        String lockAddress = lockAddressIn == null ? "" : lockAddressIn.strip();
        if (!LOCK_ADDRESS.matcher(lockAddress).matches()) throw new AdminException(400, "INVALID_LOCK_ADDRESS", "簽核鎖位址需為 0x 加 40 碼十六進位。");
        lockAddress = lockAddress.toLowerCase();
        String note = noteIn == null || noteIn.isBlank() ? null : noteIn.strip();
        if (note != null && note.length() > NOTE_MAX) throw new AdminException(400, "INVALID_REQUEST", "備註最多 " + NOTE_MAX + " 字。");
        if (note != null && note.indexOf('\0') >= 0) throw new AdminException(400, "INVALID_REQUEST", "備註不可含 NUL 字元。");   // PostgreSQL 的文字欄位不收
        String address = activeAddress(id);
        verifyBinding(challenge, signature, before.code(), address, lockAddress);
        gate.requirePassword(p, password, AdminAction.SIGN_LOCK_KEY_ADD, id, before.name());

        String lockAddr = lockAddress;
        Instant now = clock.instant();
        try {
            locked(() -> tx.executeWithoutResult(s -> {
                lock.lock(id);
                InstitutionRow cur = require(id);
                if (!activeAddress(id).equals(address)) throw proofInvalid("簽名地址剛剛變更，請重新產生綁定文字。");
                Lock current = signLocks.lock(address);
                if (current.lockAddresses().contains(lockAddr)) throw alreadyRegistered();
                if (current.keys().size() >= SignLockStore.MAX_KEYS) throw keyCountInvalid("一個簽名地址最多登記 " + SignLockStore.MAX_KEYS + " 個簽核鎖位址。");
                if (signLocks.proofUsed(address, challenge)) throw proofInvalid("這段綁定文字已經使用過，請重新產生。");
                signLocks.insertKey(new Key(Ids.newId("slk"), address, lockAddr, note, challenge, signature.strip().toLowerCase(), now));
                signLocks.savePolicy(address, current.policy().required(), now, p.username());
                String what = lockAddr + (note == null ? "" : "（" + note + "）");
                log(p, AdminAction.SIGN_LOCK_KEY_ADD, what + "，簽名地址 " + shortAddress(address), cur);
                notify(id, address, "新增簽核鎖位址 " + what, new Fact("新增的簽核鎖位址", lockAddr), now);
            }));
        } catch (DuplicateKeyException e) {
            throw alreadyRegistered();   // 唯一索引擋下（同一個簽名地址底下未移除的位址不重複）
        }
        return institutions.detail(id);
    }

    /**
     * 移除簽核鎖位址：跟關閉簽核鎖一樣會放寬簽名的把關，走冷卻期（{@link PendingChangeService}），過了才標記移除（不刪資料）。
     * 要求簽核鎖時至少要留一個（留下的每一個都要簽），已經在等移除的位址也算拿掉了；要全部移除須先關閉簽核鎖。
     */
    public Map<String, Object> removeKey(Principal p, String id, String keyId, String password) {
        InstitutionRow before = require(id);
        gate.requirePassword(p, password, AdminAction.SIGN_LOCK_KEY_REMOVE, id, before.name());
        Instant now = clock.instant();
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            String address = activeAddress(id);
            Lock current = signLocks.lock(address);
            Key key = current.keys().stream().filter(k -> k.id().equals(keyId)).findFirst()
                .orElseThrow(() -> new AdminException(404, "LOCK_KEY_NOT_FOUND", "簽核鎖位址不存在或已移除。"));
            if (pendingChanges.hasPending(id, PendingChangeStore.SIGN_LOCK_KEY_REMOVE, keyId)) {
                throw new AdminException(409, "CHANGE_PENDING", "這個簽核鎖位址已經在等移除。");
            }
            long removing = pendingChanges.pending(id).stream().filter(c -> c.kind().equals(PendingChangeStore.SIGN_LOCK_KEY_REMOVE) && address.equals(c.address())).count();
            if (current.policy().required() && current.keys().size() - removing <= 1) {
                throw keyCountInvalid("這個簽名地址要求簽核鎖，至少要留一個簽核鎖位址；要全部移除請先關閉簽核鎖。");
            }
            String what = key.lockAddress() + (key.note() == null ? "" : "（" + key.note() + "）");
            Change c = pendingChanges.schedule(p, cur, PendingChangeStore.SIGN_LOCK_KEY_REMOVE, "移除簽核鎖位址 " + what,
                PendingChangeService.keyRemoveDetails(address, key.lockAddress()), address, keyId, null, now);
            log(p, AdminAction.SIGN_LOCK_KEY_REMOVE, "待生效（" + pendingChanges.scheduledNote(c) + "）：" + what + "，簽名地址 " + shortAddress(address), cur);
        }));
        return institutions.detail(id);
    }

    /**
     * 開啟或關閉簽核鎖。開啟立即生效；關閉走冷卻期（{@link PendingChangeService}），過了才關。開啟後，登記的（未移除的）簽核鎖位址每一個都要簽；還沒有登記任何位址時不能開啟。
     * 沒有變更回 409 INVALID_STATE。一次記一筆操作紀錄、產生一封通知信。
     */
    public Map<String, Object> update(Principal p, String id, String password, JsonNode requiredIn) {
        InstitutionRow before = require(id);
        if (requiredIn == null || !requiredIn.isBoolean()) throw new AdminException(400, "INVALID_REQUEST", "required 需為 true 或 false。");
        boolean required = requiredIn.asBoolean();
        AdminAction action = required ? AdminAction.SIGN_LOCK_ENABLE : AdminAction.SIGN_LOCK_DISABLE;
        gate.requirePassword(p, password, action, id, before.name());
        Instant now = clock.instant();
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            String address = activeAddress(id);
            Lock current = signLocks.lock(address);
            if (current.policy().required() == required) throw new AdminException(409, "INVALID_STATE", "簽核鎖設定沒有變更。");
            int keys = current.keys().size();
            if (required && keys == 0) throw keyCountInvalid("還沒有登記簽核鎖位址，不能開啟。");
            if (!required) {
                // 關閉會放寬簽名的把關：走冷卻期，過了才關
                if (pendingChanges.hasPending(id, PendingChangeStore.SIGN_LOCK_DISABLE, null)) throw new AdminException(409, "CHANGE_PENDING", "已經有一筆待生效的關閉簽核鎖。");
                Change c = pendingChanges.schedule(p, cur, PendingChangeStore.SIGN_LOCK_DISABLE, "關閉簽核鎖（簽名地址 " + shortAddress(address) + "）",
                    PendingChangeService.lockDisableDetails(address), address, null, null, now);
                log(p, action, "待生效（" + pendingChanges.scheduledNote(c) + "）：關閉，簽名地址 " + shortAddress(address), cur);
                return;
            }
            signLocks.savePolicy(address, true, now, p.username());
            log(p, action, "開啟（登記 " + keys + " 個，每一個都要簽）" + "，簽名地址 " + shortAddress(address), cur);
            notify(id, address, "開啟簽核鎖（登記的 " + keys + " 個簽核鎖每一個都要簽）", lockAddresses(current), now);
        }));
        return institutions.detail(id);
    }

    /**
     * 驗綁定文字與持有人的簽名：五行以 \n 分隔、沒有結尾換行、逐字符合；Customer 與 Address 是這家客戶目前的值、
     * Lock 等於要新增的位址；以 EIP-191 從簽名還原出的簽名者必須等於 Lock。
     * 沒有期限：綁定文字綁了客戶、簽名地址與簽核鎖位址，用過即作廢，送出又要登入後台並再輸入密碼。
     */
    static void verifyBinding(String challenge, String signature, String customerCode, String address, String lockAddress) {
        if (challenge == null || challenge.isEmpty()) throw proofInvalid("缺少綁定文字。");
        if (signature == null || signature.isBlank()) throw proofInvalid("缺少持有人的簽名。");
        String[] lines = challenge.length() > CHALLENGE_MAX ? new String[0] : challenge.split("\n", -1);
        if (lines.length != 5 || !lines[0].equals(BINDING_HEADER) || !NONCE.matcher(lines[4]).matches()) {
            throw proofInvalid("綁定文字格式不符。");
        }
        if (!lines[1].equals("Customer: " + customerCode) || !lines[2].equals("Address: " + address) || !lines[3].equals("Lock: " + lockAddress)) {
            throw proofInvalid("綁定文字的客戶、簽名地址或簽核鎖位址與這次新增的不符。");
        }
        String sig = signature.strip();
        if (!SIGNATURE.matcher(sig).matches()) throw proofInvalid("持有人的簽名需為 0x 開頭的 65 bytes 十六進位。");
        String signer;
        try {
            signer = Secp256k1.recoverSigner(Secp256k1.personalMessageHash(challenge.getBytes(StandardCharsets.UTF_8)), Secp256k1.fromHex(sig));
        } catch (IllegalArgumentException e) {
            throw proofInvalid("持有人的簽名無法還原簽名者。");
        }
        if (!signer.equals(lockAddress)) throw proofInvalid("持有證明不符：簽名不是由這個簽核鎖位址簽出的。");
    }

    /** 通知信「簽核鎖設定變更」：客戶技術聯絡人與指定信箱（依範本設定），與操作同一個交易。 */
    private void notify(String institutionId, String address, String changes, Fact lockFact, Instant now) {
        mail.generate(SecurityEvent.SIGN_LOCK_CHANGED, institutionId, now, Map.of("簽名地址", address, "變更內容", changes, "時間", MailService.taipeiTime(now)),
            lockFacts(address, changes, lockFact));
    }

    /** 簽核鎖相關的事件摘要：簽名地址、變更內容，加上這次牽涉的簽核鎖位址。 */
    static List<Fact> lockFacts(String address, String changes, Fact lockFact) {
        List<Fact> facts = new ArrayList<>(List.of(new Fact("簽名地址", address), new Fact("變更內容", changes)));
        if (lockFact != null) facts.add(lockFact);
        return facts;
    }

    /** 這個簽名地址目前登記的簽核鎖位址（事件摘要用）。 */
    static Fact lockAddresses(Lock lock) {
        return new Fact("登記的簽核鎖位址", String.join("、", lock.keys().stream().map(Key::lockAddress).toList()));
    }

    private String activeAddress(String institutionId) {
        return store.addresses(institutionId).stream().filter(a -> a.retiredAt() == null).map(AddressRow::address).findFirst()
            .orElseThrow(() -> new AdminException(409, "INVALID_STATE", "找不到這家客戶目前的簽名地址。"));
    }

    private InstitutionRow require(String id) {
        InstitutionRow r = store.find(id);
        if (r == null) throw new AdminException(404, "INSTITUTION_NOT_FOUND", "客戶不存在。");
        return r;
    }

    private void log(Principal p, AdminAction action, String detail, InstitutionRow target) {
        adminStore.insertAdminLog(p.username(), p.displayName(), action, target.id(), target.name(), detail, p.ip(), "ok");
    }

    private void locked(Runnable action) {
        try {
            action.run();
        } catch (RowLockTimeoutException e) {
            throw new AdminException(503, "CONCURRENT_OPERATION", "這家客戶的另一個操作正在處理，請稍後重試。").retryAfter(5);
        }
    }

    static String shortAddress(String a) {
        return a.substring(0, 6) + "…" + a.substring(a.length() - 4);
    }

    private static AdminException proofInvalid(String message) {
        return new AdminException(400, "LOCK_PROOF_INVALID", message);
    }

    private static AdminException alreadyRegistered() {
        return new AdminException(409, "LOCK_KEY_ALREADY_REGISTERED", "這個簽核鎖位址已登記在這個簽名地址底下。");
    }

    private static AdminException keyCountInvalid(String message) {
        return new AdminException(409, "LOCK_KEY_COUNT_INVALID", message);
    }
}
