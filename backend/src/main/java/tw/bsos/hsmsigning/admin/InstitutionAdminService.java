package tw.bsos.hsmsigning.admin;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.ActivationRow;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.AddressRow;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.InstitutionRow;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.KeyRow;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.RecentCalls;
import tw.bsos.hsmsigning.api.ApiKeyGrace;
import tw.bsos.hsmsigning.api.Ids;
import tw.bsos.hsmsigning.api.IpRange;
import tw.bsos.hsmsigning.change.PendingChangeStore;
import tw.bsos.hsmsigning.change.PendingChangeStore.Change;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.db.RowLockTimeoutException;
import tw.bsos.hsmsigning.hsm.HsmDuplicateLabelException;
import tw.bsos.hsmsigning.hsm.HsmKey;
import tw.bsos.hsmsigning.hsm.HsmKeyExistsException;
import tw.bsos.hsmsigning.hsm.HsmKeyLabels;
import tw.bsos.hsmsigning.hsm.HsmKeyNotFoundException;
import tw.bsos.hsmsigning.hsm.HsmKeyPairException;
import tw.bsos.hsmsigning.hsm.HsmKeyUnusableException;
import tw.bsos.hsmsigning.hsm.HsmService;
import tw.bsos.hsmsigning.hsm.HsmUnavailableException;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailService.Fact;
import tw.bsos.hsmsigning.mail.MailType;
import tw.bsos.hsmsigning.mail.SecurityEvent;
import tw.bsos.hsmsigning.security.ActivationCodes;
import tw.bsos.hsmsigning.security.Argon2idHasher;
import tw.bsos.hsmsigning.security.ChangeCooldown;
import tw.bsos.hsmsigning.signlock.SignLockStore;

/**
 * 後台「客戶管理」的動作：新增、編輯、更換憑證、變更地址、重新產生啟用碼、IP 白名單、撤銷 API Key、停用、恢復。
 * 更換憑證與重新產生啟用碼（含恢復時重發）走冷卻期：先通知客戶，過了才生效（{@link PendingChangeService}）。
 * 每個動作：高風險的先過密碼閘門（在開交易之前，見 {@link AdminGate}）→ 向 HSM 要的先要（交易之外）→ 一個資料庫交易：
 * 鎖客戶列、重讀再判斷、改資料、寫操作紀錄。所以不論哪一步失敗，資料庫裡都不會有半成品；HSM 最多多一把沒用到的私鑰，
 * 金鑰代號是固定的（客戶編號加序號），重試時會重用那把，不會越積越多。
 * 通知信（{@link MailService}）在同一個交易裡產生：操作成功才有信，操作回滾信也不會留下。
 * 簽核鎖的設定操作在 {@link SignLockAdminService}；客戶詳情的 signLock 與變更地址時的複製在這裡。
 */
@Service
public class InstitutionAdminService {
    private static final Logger LOG = LoggerFactory.getLogger(InstitutionAdminService.class);
    /** 批次詳情一次最多幾家（GET 的 ids 放在網址，100 個約 2.5KB，在閘道與 Tomcat 的網址長度上限內）。 */
    public static final int MAX_BATCH = 100;

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    /**
     * 聯絡電話：去掉前後空白後 7 到 30 個字，只收半形數字、加號、減號、括號、空白（U+0020）與 #，其中數字至少 7 個。
     * 正規表示式與前端 frontend/src/lib/institution-profile.ts 的 PHONE 相同，改一邊要改另一邊（前端的 npm run check:phone 會比對）；不用 \s（會收 tab、換行）。
     * 去掉前後空白用 strip()，不去不換行空白（U+00A0）；前端的 trim() 會去，所以後台畫面送來的值這裡一定收。
     */
    private static final Pattern PHONE = Pattern.compile("^(?=(?:[^0-9]*[0-9]){7})[0-9+\\-()# ]{7,30}$");
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}(/\\d{1,2})?$");
    static final int MAX_ALLOWLIST = 20;

    private final HsmKeyLabels labels;
    private final InstitutionAdminStore store;
    private final SignLockStore signLocks;
    private final AdminStore adminStore;
    private final AdminGate gate;
    private final HsmService hsm;
    private final Argon2idHasher hasher;
    private final MailService mail;
    private final ChangeCooldown cooldown;
    private final PendingChangeService pendingChanges;
    private final InstitutionLock lock;
    private final Clock clock;
    private final TransactionTemplate tx;
    /** 向 HSM 要金鑰的代號（客戶編號加序號）要一次一個：兩個同時進來會要到同一個代號。 */
    // 只在單一服務實例內序列化；多個實例同時新增客戶時靠資料庫的唯一限制擋下，無主的私鑰下次重用
    private final ReentrantLock keyAllocation = new ReentrantLock();

    InstitutionAdminService(InstitutionAdminStore store, SignLockStore signLocks, AdminStore adminStore, AdminGate gate, ObjectProvider<HsmService> hsm,
                            Argon2idHasher hasher, MailService mail, ChangeCooldown cooldown, PendingChangeService pendingChanges, InstitutionLock lock, Clock clock, TransactionTemplate tx, HsmKeyLabels labels) {
        this.store = store;
        this.labels = labels;
        this.signLocks = signLocks;
        this.adminStore = adminStore;
        this.gate = gate;
        this.hsm = hsm.getIfAvailable();
        this.hasher = hasher;
        this.mail = mail;
        this.cooldown = cooldown;
        this.pendingChanges = pendingChanges;
        this.lock = lock;
        this.clock = clock;
        this.tx = tx;
    }

    public record Cert(String fingerprint, String expiresAt, String subject) {}

    public record Profile(String name, String taxId, String contactName, String contactEmail, String contactPhone, String note) {}

    public record NewInstitution(Profile profile, List<String> ipAllowlist, Cert clientCert) {}

    public List<Map<String, Object>> list() {
        Instant now = clock.instant();
        Map<String, Boolean> usable = store.institutionsWithUsableKey(now);
        Map<String, String> addresses = store.activeAddresses();
        List<Map<String, Object>> out = new ArrayList<>();
        for (InstitutionRow r : store.list()) {
            Map<String, Object> m = summary(r, usable.getOrDefault(r.id(), false));
            m.put("activeAddress", addresses.get(r.id()));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> detail(String id) {
        InstitutionRow r = require(id);
        return detailOf(r);
    }

    /**
     * 一次取多家客戶的詳情：每一項與單筆詳情相同。重複的 id 只回一次，不存在的略過不報錯
     * （列表與批次之間剛好被刪掉的不該讓整頁失敗），順序照請求的 id。「誰有可用的 API Key」整批只算一次。
     */
    public List<Map<String, Object>> details(List<String> ids) {
        Set<String> unique = new LinkedHashSet<>(ids);
        if (unique.isEmpty()) throw new AdminException(400, "INVALID_REQUEST", "缺少 ids（客戶 id，以逗號分隔）。");
        if (unique.size() > MAX_BATCH) throw new AdminException(400, "INVALID_REQUEST", "一次最多 " + MAX_BATCH + " 家。");
        Instant now = clock.instant();
        Map<String, Boolean> usable = store.institutionsWithUsableKey(now);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : unique) {
            InstitutionRow r = store.find(id);
            if (r != null) out.add(detailOf(r, usable, now));
        }
        return out;
    }

    /**
     * 新增客戶：登記憑證與 IP 白名單、向 HSM 產生簽名私鑰、產生一次性啟用碼。客戶自行以啟用碼換取 API Key。
     * 先檢查再向 HSM 要金鑰（統一編號或憑證指紋已被用就不要白白產生一把），最後一個交易寫入全部；啟用碼明文只在這次回應。
     */
    public Map<String, Object> create(Principal p, NewInstitution in) {
        Profile profile = validProfile(in.profile());
        Cert cert = validCert(in.clientCert());
        List<String> cidrs = validAllowlist(in.ipAllowlist());
        keyAllocation.lock();
        try {
            return createLocked(p, profile, cert, cidrs);
        } finally {
            keyAllocation.unlock();
        }
    }

    private Map<String, Object> createLocked(Principal p, Profile profile, Cert cert, List<String> cidrs) {
        // 拿到鎖之後才查：同時送出的兩筆，後到的那筆在這裡就被擋下，不會先向 HSM 要一把金鑰
        refuseTaxIdOrCertInUse(profile, cert);
        String code = store.nextCode();
        AllocatedKey allocated = keyFor(labels.of(code, 1));
        HsmKey key = allocated.key();
        String activationCode = ActivationCodes.generate();
        String activationHash = hasher.hash(ActivationCodes.normalize(activationCode));
        Instant now = clock.instant();
        String id = Ids.newId("ins");
        Instant expires = expiresAt(cert.expiresAt());
        InstitutionRow row = new InstitutionRow(id, code, profile.name(), profile.taxId(), profile.contactName(), profile.contactEmail(), blank(profile.contactPhone()),
            blank(profile.note()), "active", null, null, null, cert.fingerprint(), blank(cert.subject()), expires, now, 2, cidrs.isEmpty() ? null : now, now, now);
        String actId = Ids.newId("act");

        try {
            tx.executeWithoutResult(s -> {
                store.insertInstitution(row);
                if (!cidrs.isEmpty()) store.replaceAllowlist(id, cidrs, now);
                store.insertAddress(Ids.newId("adr"), id, 1, key.label(), key.address(), key.publicKey(), now);
                store.insertActivation(actId, id, activationHash, ActivationCodes.hint(activationCode), p.username(), now, null);
                log(p, AdminAction.CUSTOMER_CREATE, "統一編號 " + profile.taxId() + "，聯絡人 " + profile.contactName(), row);
                log(p, AdminAction.CLIENT_CERT_REGISTER, "指紋 " + shortFingerprint(cert.fingerprint()) + "…，到期 " + cert.expiresAt(), row);
                log(p, AdminAction.ADDRESS_ADD, key.address() + "（HSM 金鑰代號 " + key.label() + "）", row);
                if (allocated.reused()) log(p, AdminAction.HSM_KEY_REUSE, reuseDetail(key), row);
                log(p, AdminAction.IP_ALLOWLIST_UPDATE, cidrs.isEmpty() ? "未設定（不檢查來源 IP）" : String.join("、", cidrs), row);
                log(p, AdminAction.ACTIVATION_CODE_ISSUE, ActivationCodes.hint(activationCode) + "，" + ActivationCodes.TTL.toHours() + " 小時內有效", row);
                mail.generate(MailType.INSTITUTION_CREATED, id, Map.of());
            });
        } catch (DuplicateKeyException e) {
            refuseTaxIdOrCertInUse(profile, cert);
            throw concurrent("客戶編號剛好被另一個操作使用，請重新送出。");
        }
        Map<String, Object> out = detailOf(require(id));
        out.put("signingAddress", addressBody(store.addresses(id).get(0)));
        out.put("activationCode", activationCode);
        out.put("activationExpiresAt", now.plus(ActivationCodes.TTL).toString());
        return out;
    }

    /** 新增客戶時，統一編號或憑證指紋已有另一家客戶在用就拒絕。 */
    private void refuseTaxIdOrCertInUse(Profile profile, Cert cert) {
        if (store.taxIdInUse(profile.taxId(), null)) throw taxIdInUse();
        if (store.certFingerprintInUse(cert.fingerprint(), null)) throw certInUse();
    }

    /**
     * 編輯客戶資料。改聯絡 Email 要再驗密碼：聯絡 Email 是安全通知的收件人，先改掉它、再動客戶的簽名能力，客戶就不會知道。
     * 改了聯絡 Email 時，新舊信箱都收到「聯絡 Email 變更」，舊信箱在冷卻期內繼續收所有安全相關的通知信（{@link MailService}）。
     * 其他欄位不驗密碼。
     */
    public Map<String, Object> update(Principal p, String id, String password, Profile in) {
        Profile profile = validProfile(in);
        InstitutionRow first = require(id);
        boolean emailChanging = !first.contactEmail().equals(profile.contactEmail());
        if (emailChanging) gate.requirePassword(p, password, AdminAction.CUSTOMER_UPDATE, id, first.name());
        Instant now = clock.instant();
        try {
            locked(() -> tx.executeWithoutResult(s -> {
                lock.lock(id);
                InstitutionRow before = require(id);
                boolean emailChanged = !before.contactEmail().equals(profile.contactEmail());
                // 驗密碼之後、拿到鎖之前，聯絡 Email 被另一個操作改了：這次沒驗密碼，不能順手把它改回去
                if (emailChanged && !emailChanging) throw concurrent("聯絡 Email 剛好被另一個操作變更，請重新整理後再試。");
                if (store.taxIdInUse(profile.taxId(), id)) throw taxIdInUse();
                List<String> changed = new ArrayList<>();
                diff(changed, "公司名稱", before.name(), profile.name());
                diff(changed, "統一編號", before.taxId(), profile.taxId());
                diff(changed, "聯絡人", before.contactName(), profile.contactName());
                diff(changed, "聯絡 Email", before.contactEmail(), profile.contactEmail());
                diff(changed, "聯絡電話", before.contactPhone(), blank(profile.contactPhone()));
                diff(changed, "備註", before.note(), blank(profile.note()));
                store.updateProfile(id, profile.name(), profile.taxId(), profile.contactName(), profile.contactEmail(), blank(profile.contactPhone()), blank(profile.note()), now);
                if (emailChanged) {
                    Instant until = now.plus(cooldown.duration());
                    store.insertPreviousContact(id, before.contactEmail(), now, until, p.username());
                    changed.add("舊 Email 在 " + MailService.taipeiTime(until) + " 前續收安全通知");
                    // 舊信箱已記進續收名單，這封信會寄給新、舊兩個信箱
                    mail.generate(SecurityEvent.CONTACT_EMAIL_CHANGED, id, now, Map.of("舊Email", before.contactEmail(), "新Email", profile.contactEmail(),
                        "時間", MailService.taipeiTime(now), "續收期限", MailService.taipeiTime(until)),
                        List.of(new Fact("舊 Email", before.contactEmail()), new Fact("新 Email", profile.contactEmail()),
                            new Fact("舊 Email 續收安全通知至", MailService.taipeiTime(until))));
                }
                log(p, AdminAction.CUSTOMER_UPDATE, changed.isEmpty() ? "未變更欄位" : String.join("；", changed), before);
            }));
        } catch (DuplicateKeyException e) {
            if (store.taxIdInUse(profile.taxId(), id)) throw taxIdInUse();
            throw e;
        }
        return detailOf(require(id));
    }

    /**
     * 更換客戶端憑證：不當下生效，登記一筆待生效的變更、通知客戶，冷卻期過了（或客戶用目前的憑證提早同意）才換（{@link PendingChangeService}）。
     * 拿到新憑證的人就能用客戶的身分重新啟用，所以不能讓管理員一個人當下換掉。同一家客戶同時只能有一筆待生效的憑證更換。
     */
    public Map<String, Object> replaceCert(Principal p, String id, String password, Cert in) {
        InstitutionRow before = require(id);
        Cert cert = validCert(in);
        gate.requirePassword(p, password, AdminAction.CLIENT_CERT_REPLACE, id, before.name());
        Instant now = clock.instant();
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            if (store.certFingerprintInUse(cert.fingerprint(), id)) throw certInUse();
            if (cur.certFingerprint().equals(cert.fingerprint())) throw new AdminException(409, "INVALID_STATE", "這張憑證就是目前登記的憑證。");
            if (pendingChanges.hasPending(id, PendingChangeStore.CERT_REPLACE, null)) throw changePending("憑證更換");
            String summary = "更換客戶端憑證：新憑證指紋 " + shortFingerprint(cert.fingerprint()) + "…，到期 " + cert.expiresAt();
            Change c = pendingChanges.schedule(p, cur, PendingChangeStore.CERT_REPLACE, summary, PendingChangeService.certDetails(cert.fingerprint()), null, null,
                new PendingChangeService.NewCert(cert.fingerprint(), blank(cert.subject()), expiresAt(cert.expiresAt())), now);
            log(p, AdminAction.CLIENT_CERT_REPLACE, "待生效（" + pendingChanges.scheduledNote(c) + "）：" + shortFingerprint(cur.certFingerprint()) + "… → "
                + shortFingerprint(cert.fingerprint()) + "…，到期 " + cert.expiresAt(), cur);
        }));
        return detailOf(require(id));
    }

    /** 取消一筆待生效的變更（要再驗密碼），回客戶詳情。 */
    public Map<String, Object> cancelPendingChange(Principal p, String id, String changeId, String password) {
        pendingChanges.cancel(p, id, changeId, password);
        return detailOf(require(id));
    }

    /** 這家客戶已結束的變更（生效、取消、失敗），結束時間新的在前。只讀，不寫操作紀錄。 */
    public List<Map<String, Object>> endedChanges(String id) {
        require(id);
        return pendingChanges.ended(id);
    }

    private static AdminException changePending(String what) {
        return new AdminException(409, "CHANGE_PENDING", "已經有一筆待生效的" + what + "；要改內容請先取消那一筆。");
    }

    /**
     * 變更簽名地址：請 HSM 產生一把新私鑰，舊地址保留為歷史、不能再簽。要確認資產已搬遷。
     * 金鑰代號是客戶編號加序號：HSM 成功、資料庫失敗時，重試會重用同一把，不會多出無主的私鑰。
     * 簽核鎖設定（要求與否、未移除的位址）在同一個交易複製到新地址，寫進同一筆操作紀錄；舊地址的設定保留供查詢。
     */
    public Map<String, Object> changeAddress(Principal p, String id, String password, String reason, Boolean assetsMigrated) {
        if (!Boolean.TRUE.equals(assetsMigrated)) throw new AdminException(400, "ASSETS_NOT_CONFIRMED", "請先與客戶確認資產已搬遷到新地址，並勾選確認。");
        String why = trimmedLimited(reason, 200, "原因");
        InstitutionRow before = require(id);
        gate.requirePassword(p, password, AdminAction.ADDRESS_CHANGE, id, before.name());
        keyAllocation.lock();
        try {
            return changeAddressLocked(p, id, why);
        } finally {
            keyAllocation.unlock();
        }
    }

    private Map<String, Object> changeAddressLocked(Principal p, String id, String why) {
        InstitutionRow before = require(id);
        int seq = before.addressSeqNext();
        AllocatedKey allocated = keyFor(labels.of(before.code(), seq));
        HsmKey key = allocated.key();
        Instant now = clock.instant();
        Map<String, Object>[] result = new Map[1];
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            if (cur.addressSeqNext() != seq) throw concurrent("地址剛好被另一個操作變更，請重新整理後再試。");
            AddressRow previous = store.addresses(id).stream().filter(a -> a.retiredAt() == null).findFirst().orElse(null);
            if (previous == null || !store.retireActiveAddress(id, now)) throw new AdminException(409, "INVALID_STATE", "找不到目前的簽名地址。");
            String newId = Ids.newId("adr");
            store.insertAddress(newId, id, seq, key.label(), key.address(), key.publicKey(), now);
            store.setAddressSeqNext(id, seq + 1, now);
            String lockCopied = copySignLock(p, previous.address(), key.address(), now);
            log(p, AdminAction.ADDRESS_CHANGE, previous.address() + " → " + key.address() + "（HSM 金鑰代號 " + key.label() + "）；原因：" + (why == null ? "未填寫" : why) + lockCopied, cur);
            if (allocated.reused()) log(p, AdminAction.HSM_KEY_REUSE, reuseDetail(key), cur);
            mail.generate(SecurityEvent.ADDRESS_CHANGED, id, now, Map.of("舊地址", previous.address(), "新地址", key.address(), "時間", MailService.taipeiTime(now)),
                List.of(new Fact("舊簽名地址（已停止簽名）", previous.address()), new Fact("新簽名地址", key.address())));
            // 舊地址上還在等的簽核鎖變更不會生效，也不轉到新地址：當下結案，不留到冷卻期結束
            pendingChanges.failSignLockChanges(cur, previous.address(), now);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("previous", addressBody(previous));
            m.put("next", addressBody(new AddressRow(newId, seq, key.label(), key.address(), key.publicKey(), now, null)));
            result[0] = m;
        }));
        Map<String, Object> out = detailOf(require(id));
        out.put("addressChange", result[0]);
        return out;
    }

    /**
     * 把舊地址的簽核鎖設定複製到新地址（要在交易內、客戶列已鎖定時呼叫）。新地址的簽核鎖位址沿用原本的登記時間與持有證明，
     * 設定的更新時間與更新人是這次變更。不要求且沒有任何簽核鎖位址時不複製（新地址就是預設的不要求）；要求簽核鎖時即使沒有位址也照樣複製，
     * 新地址一樣拒簽，不會因為換地址而放行。回傳寫進操作紀錄的說明。
     */
    private String copySignLock(Principal p, String from, String to, Instant now) {
        SignLockStore.Lock lock = signLocks.lock(from);
        if (lock.keys().isEmpty() && !lock.policy().required()) return "";
        signLocks.savePolicy(to, lock.policy().required(), now, p.username());
        for (SignLockStore.Key k : lock.keys()) {
            signLocks.insertKey(new SignLockStore.Key(Ids.newId("slk"), to, k.lockAddress(), k.note(), k.proofMessage(), k.proofSignature(), k.boundAt()));
        }
        return "；簽核鎖設定（" + (lock.policy().required() ? "要求" : "不要求") + "、" + lock.keys().size() + " 個位址）複製到新地址";
    }

    /**
     * 重新產生啟用碼：舊的 API Key 全部撤銷、未用的啟用碼作廢（當下生效），客戶回到待啟用；新啟用碼只在這次回應出現，
     * 但冷卻期過了（或客戶提早同意）才能用，72 小時的效期從那時起算。
     */
    public Map<String, Object> regenerateActivation(Principal p, String id, String password) {
        InstitutionRow before = require(id);
        gate.requirePassword(p, password, AdminAction.ACTIVATION_CODE_ISSUE, id, before.name());
        String code = ActivationCodes.generate();
        String hash = hasher.hash(ActivationCodes.normalize(code));
        Instant now = clock.instant();
        Instant[] usableFrom = new Instant[1];
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            usableFrom[0] = reissue(p, require(id), code, hash, now, "重新產生啟用碼");
        }));
        Map<String, Object> out = detailOf(require(id));
        putActivation(out, code, usableFrom[0]);
        return out;
    }

    private static void putActivation(Map<String, Object> out, String code, Instant usableFrom) {
        out.put("activationCode", code);
        out.put("activationUsableFrom", usableFrom.toString());
        out.put("activationExpiresAt", usableFrom.plus(ActivationCodes.TTL).toString());
    }

    public Map<String, Object> updateAllowlist(Principal p, String id, String password, List<String> ips) {
        InstitutionRow before = require(id);
        // 沒帶 ips 多半是呼叫端寫錯，不能當成「清空」而默默關掉來源 IP 檢查；要關掉請明確送空陣列
        if (ips == null) throw new AdminException(400, "INVALID_REQUEST", "缺少 ips；要關閉來源 IP 檢查請送空陣列。");
        List<String> cidrs = validAllowlist(ips);
        gate.requirePassword(p, password, AdminAction.IP_ALLOWLIST_UPDATE, id, before.name());
        Instant now = clock.instant();
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            store.replaceAllowlist(id, cidrs, now);
            log(p, AdminAction.IP_ALLOWLIST_UPDATE, cidrs.isEmpty() ? "清空（不限制來源 IP）" : String.join("、", cidrs), cur);
        }));
        return detailOf(require(id));
    }

    public Map<String, Object> revokeKey(Principal p, String id, String keyId, String password) {
        InstitutionRow before = require(id);
        gate.requirePassword(p, password, AdminAction.API_KEY_REVOKE, id, before.name());
        Instant now = clock.instant();
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            KeyRow key = store.keys(id).stream().filter(k -> k.id().equals(keyId)).findFirst().orElseThrow(() -> new AdminException(404, "KEY_NOT_FOUND", "API Key 不存在或不屬於這家客戶。"));
            if (!store.revokeKey(id, keyId, now)) throw new AdminException(409, "KEY_ALREADY_REVOKED", "API Key 已是撤銷狀態。");
            log(p, AdminAction.API_KEY_REVOKE, "撤銷 " + key.hint(), cur);
            mail.generate(SecurityEvent.API_KEY_REVOKED, id, now, Map.of("操作", "撤銷 API Key", "API Key", key.hint(), "時間", MailService.taipeiTime(now)),
                List.of(new Fact("撤銷的 API Key", key.hint())));
        }));
        return detailOf(require(id));
    }

    public Map<String, Object> suspend(Principal p, String id, String password, String reason) {
        InstitutionRow before = require(id);
        String why = trimmedLimited(reason, 200, "原因");
        gate.requirePassword(p, password, AdminAction.CUSTOMER_SUSPEND, id, before.name());
        Instant now = clock.instant();
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            if (!cur.status().equals("active")) throw new AdminException(409, "INVALID_STATE", "客戶已經是停用或凍結狀態。");
            store.suspend(id, why, now);
            log(p, AdminAction.CUSTOMER_SUSPEND, why == null ? "未填寫原因" : "原因：" + why, cur);
            mail.generate(SecurityEvent.SUSPENDED, id, now, Map.of("狀態", "停用", "時間", MailService.taipeiTime(now), "原因", why == null ? "未填寫" : why),
                List.of(new Fact("停用方式", "由本服務停用"), new Fact("原因", why == null ? "未填寫" : why)));
        }));
        return detailOf(require(id));
    }

    /**
     * 恢復客戶。客戶自助凍結的預設一併撤銷全部 API Key 並重發啟用碼（reissue 可取消）；
     * 管理員停用的預設不撤銷，原本的 API Key 繼續可用。
     */
    public Map<String, Object> resume(Principal p, String id, String password, Boolean reissueOption) {
        InstitutionRow before = require(id);
        gate.requirePassword(p, password, AdminAction.CUSTOMER_RESUME, id, before.name());
        boolean mayReissue = reissueOption == null || reissueOption;
        String code = mayReissue ? ActivationCodes.generate() : null;
        String hash = code == null ? null : hasher.hash(ActivationCodes.normalize(code));
        Instant now = clock.instant();
        Instant[] reissued = {null};
        locked(() -> tx.executeWithoutResult(s -> {
            lock.lock(id);
            InstitutionRow cur = require(id);
            if (!cur.status().equals("suspended")) throw new AdminException(409, "INVALID_STATE", "客戶目前不是停用或凍結狀態。");
            boolean selfSuspended = "institution".equals(cur.suspendedBy());
            boolean reissue = reissueOption != null ? reissueOption : selfSuspended;
            store.clearSuspension(id, now);
            String base = selfSuspended ? "客戶自助凍結後，核身完成恢復 API 服務" : "恢復 API 服務";
            log(p, AdminAction.CUSTOMER_RESUME, reissue ? base + "；一併撤銷全部 API Key 並重發啟用碼" : base, cur);
            String resumeWhy = selfSuspended ? "客戶自助凍結後，已完成核身" : "管理員恢復服務";
            mail.generate(SecurityEvent.RESUMED, id, now, Map.of("狀態", "恢復", "時間", MailService.taipeiTime(now), "原因", resumeWhy),
                List.of(new Fact("原因", resumeWhy), new Fact("原有的 API Key", reissue ? "全部撤銷，另發新的啟用碼（另寄通知）" : "繼續可用")));
            if (reissue) {
                reissued[0] = reissue(p, cur, code, hash, now, "恢復時重新產生啟用碼");
            }
        }));
        Map<String, Object> out = detailOf(require(id));
        if (reissued[0] != null) putActivation(out, code, reissued[0]);
        return out;
    }

    /**
     * 撤銷全部 API Key、作廢未使用的啟用碼（當下生效），另發一組新碼並登記成待生效的變更：冷卻期過了（或客戶提早同意）才能用。
     * 還在等生效的上一次重發一併結案（它的啟用碼已作廢）。要在交易內、客戶列已鎖定時呼叫。回傳新啟用碼開始能用的時間。
     */
    private Instant reissue(Principal p, InstitutionRow inst, String code, String hash, Instant now, String why) {
        List<String> revoked = store.revokeAllKeys(inst.id(), now);
        store.supersedePendingActivations(inst.id());
        for (Change old : pendingChanges.pending(inst.id())) {
            if (old.kind().equals(PendingChangeStore.ACTIVATION_REISSUE)) pendingChanges.supersede(p, inst, old, now, PendingChangeService.NOTE_SUPERSEDED_ACTIVATION);
        }
        String actId = Ids.newId("act");
        Instant usableFrom = now.plus(cooldown.duration());
        store.insertActivation(actId, inst.id(), hash, ActivationCodes.hint(code), p.username(), now, usableFrom);
        Change c = pendingChanges.schedule(p, inst, PendingChangeStore.ACTIVATION_REISSUE, why + "：新啟用碼 " + ActivationCodes.hint(code) + " 開始可以使用",
            PendingChangeService.activationDetails(code.substring(code.length() - 4)), null, actId, null, now);
        log(p, AdminAction.ACTIVATION_CODE_ISSUE, ActivationCodes.hint(code) + "，" + MailService.taipeiTime(usableFrom) + " 起 " + ActivationCodes.TTL.toHours() + " 小時內有效（"
            + pendingChanges.scheduledNote(c) + "）" + (revoked.isEmpty() ? "" : "；撤銷 " + String.join("、", revoked)), inst);
        String revokedText = revoked.isEmpty() ? "（無）" : String.join("、", revoked);
        mail.generate(SecurityEvent.ACTIVATION_REISSUED, inst.id(), now, Map.of("操作", "重新產生啟用碼", "API Key", revokedText, "時間", MailService.taipeiTime(now)),
            List.of(new Fact("撤銷的 API Key", revokedText), new Fact("新啟用碼開始可用", MailService.taipeiTime(usableFrom) + "（變更編號 " + c.id() + "）")));
        return usableFrom;
    }

    /** 要綁給客戶的金鑰；reused 是沿用 HSM 裡已有的那一把（不是這次產生的）。 */
    private record AllocatedKey(HsmKey key, boolean reused) {}

    /**
     * 這個代號的金鑰已經在 HSM 裡（上一次沒寫進資料庫留下的）就沿用，沒有才產生。沿用前確認同代號的私鑰在、而且跟公鑰是同一對，
     * 不符合就拒絕；不看金鑰是不是 HSM 產生的（有的部署用匯入的金鑰）。
     */
    private AllocatedKey keyFor(String label) {
        if (hsm == null) throw hsmUnavailable();
        try {
            HsmKey existing;
            try {
                existing = hsm.getKey(label);
            } catch (HsmKeyNotFoundException e) {
                return new AllocatedKey(hsm.generateKey(label), false);
            } catch (HsmKeyUnusableException e) {
                // 這個代號的公鑰不是 secp256k1（例如匯入了別條曲線的金鑰）
                throw new HsmKeyPairException(label, HsmKeyPairException.Reason.NOT_SIGNABLE);
            }
            // 這個代號的金鑰已經登記在別的地址（例如資料庫還原後編號重來）：不能把別人的金鑰綁給新客戶
            if (store.addressRegistered(existing.address())) {
                throw new AdminException(409, "HSM_KEY_ALREADY_REGISTERED", "HSM 裡代號 " + label + " 的金鑰已經登記在別的簽名地址，請洽維運人員處理，不要重試。");
            }
            hsm.requireKeyPair(existing);
            LOG.info("沿用 HSM 裡已有的金鑰：HSM 金鑰代號 {}，地址 {}", label, existing.address());
            return new AllocatedKey(existing, true);
        } catch (HsmKeyPairException e) {
            LOG.warn("HSM 裡已有的金鑰不能沿用：{}", e.getMessage());
            throw new AdminException(409, "HSM_KEY_PAIR_INVALID", "HSM 裡代號 " + label
                + " " + e.reason().text + "，不能沿用，請洽維運人員處理，不要重試。");
        } catch (HsmUnavailableException e) {
            throw hsmUnavailable();
        } catch (HsmDuplicateLabelException e) {
            // HSM 裡已經有兩把同代號的金鑰，重試也不會好；記下來讓維運人員查得到是哪個代號
            LOG.warn("新增簽名地址失敗：{}", e.getMessage());
            throw new AdminException(409, "HSM_KEY_LABEL_DUPLICATE", "HSM 裡代號 " + label + " 有不只一把金鑰，請洽維運人員處理，不要重試。");
        } catch (HsmKeyExistsException e) {
            // 查的時候沒有公鑰、要產生時已有私鑰：通常是另一個請求剛好同時在建，重試就好；
            // 一直重試都這樣，就是 HSM 裡只剩私鑰的殘留，日誌留著代號讓維運人員查
            LOG.warn("新增簽名地址暫時失敗，請稍後重試：{}", e.getMessage());
            throw concurrent("HSM 裡剛好有同代號的金鑰正在建立，請稍後重試。");
        }
    }

    private static String reuseDetail(HsmKey key) {
        return "HSM 裡已有 HSM 金鑰代號 " + key.label() + " 的金鑰（不是這次產生的），確認私鑰在且與公鑰成對後沿用，地址 " + key.address();
    }

    private static AdminException concurrent(String message) {
        return new AdminException(503, "CONCURRENT_OPERATION", message).retryAfter(5);
    }

    private static AdminException hsmUnavailable() {
        return new AdminException(503, "HSM_UNAVAILABLE", "HSM 暫時無法使用，客戶尚未建立或地址尚未變更，請稍後重試。");
    }

    private static AdminException taxIdInUse() {
        return new AdminException(409, "TAX_ID_IN_USE", "此統一編號已有客戶。");
    }

    private static AdminException certInUse() {
        return new AdminException(409, "CERT_FINGERPRINT_IN_USE", "這張憑證指紋已登記在另一家客戶。");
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

    private static void diff(List<String> changed, String label, String before, String after) {
        String b = before == null ? "" : before, a = after == null ? "" : after;
        if (!b.equals(a)) changed.add(label + "：" + (b.isEmpty() ? "—" : b) + " → " + (a.isEmpty() ? "—" : a));
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String trimmedLimited(String s, int max, String field) {
        String v = blank(s);
        if (v != null) checkText(v, max, field);
        return v;
    }

    /**
     * 檢查長度，以及不可含 NUL 字元（PostgreSQL 的文字欄位不收）。
     * 欄位名稱以英文結尾（聯絡 Email）時與後面的中文隔一個空白，其他直接接上，與其他訊息的寫法相同。
     */
    private static void checkText(String v, int max, String field) {
        String gap = field.charAt(field.length() - 1) < 128 ? " " : "";
        if (v.length() > max) throw new AdminException(400, "INVALID_REQUEST", field + gap + "長度不可超過 " + max + "。");
        if (v.indexOf('\0') >= 0) throw new AdminException(400, "INVALID_REQUEST", field + gap + "不可含 NUL 字元。");
    }

    static Profile validProfile(Profile in) {
        if (in == null) throw new AdminException(400, "INVALID_REQUEST", "缺少客戶資料。");
        String name = required(in.name(), 200, "公司名稱");
        String tax = required(in.taxId(), 8, "統一編號");
        if (!isValidTaxId(tax)) throw new AdminException(400, "INVALID_REQUEST", "統一編號需為 8 碼數字且通過檢核。");
        String contact = required(in.contactName(), 100, "聯絡人");
        String email = required(in.contactEmail(), 254, "聯絡 Email");
        if (!EMAIL.matcher(email).matches() || !email.chars().allMatch(c -> c < 128)) throw new AdminException(400, "INVALID_REQUEST", "聯絡 Email 格式不正確。");
        String phone = blank(in.contactPhone());
        if (phone != null && !PHONE.matcher(phone).matches()) throw new AdminException(400, "INVALID_REQUEST", "聯絡電話只收半形數字、加號、減號、括號、空白與 #，長度 7 到 30，至少 7 個數字。");
        return new Profile(name, tax, contact, email, phone, trimmedLimited(in.note(), 1000, "備註"));
    }

    private static String required(String v, int max, String field) {
        String s = blank(v);
        if (s == null) throw new AdminException(400, "INVALID_REQUEST", "缺少" + field + "。");
        checkText(s, max, field);
        return s;
    }

    /** 統一編號檢核（財政部 2023 年起之規則：加權和除以 5 餘 0；第 7 碼為 7 時放寬）。與前端相同。 */
    static boolean isValidTaxId(String id) {
        if (!id.matches("\\d{8}")) return false;
        int[] weights = {1, 2, 1, 2, 1, 2, 4, 1};
        int sum = 0;
        for (int i = 0; i < 8; i++) {
            int p = (id.charAt(i) - '0') * weights[i];
            sum += p / 10 + p % 10;
        }
        if (sum % 5 == 0) return true;
        return id.charAt(6) == '7' && (sum + 1) % 5 == 0;
    }

    Cert validCert(Cert in) {
        if (in == null) throw new AdminException(400, "INVALID_REQUEST", "缺少客戶端憑證。");
        String fp = in.fingerprint() == null ? "" : in.fingerprint().replaceAll("[:\\s]", "").toUpperCase();
        if (!fp.matches("[0-9A-F]{64}")) throw new AdminException(400, "INVALID_REQUEST", "憑證指紋需為 64 碼十六進位的 SHA-256。");
        LocalDate day = parseDay(in.expiresAt());
        if (day.isBefore(LocalDate.ofInstant(clock.instant(), TAIPEI))) throw new AdminException(400, "INVALID_REQUEST", "憑證到期日不可早於今天。");
        return new Cert(fp, day.toString(), trimmedLimited(in.subject(), 500, "憑證主體"));
    }

    private static LocalDate parseDay(String v) {
        LocalDate day;
        try {
            day = LocalDate.parse(v == null ? "" : v.strip());
        } catch (DateTimeParseException e) {
            throw new AdminException(400, "INVALID_REQUEST", "憑證到期日需為 YYYY-MM-DD。");
        }
        // LocalDate 收「+10000-01-01」這種五位數以上的年份：SQL Server 的 datetimeoffset 存不下、算到期時刻也可能溢位，都會變成 500
        if (day.getYear() > 9999) throw new AdminException(400, "INVALID_REQUEST", "憑證到期日需為 YYYY-MM-DD。");
        return day;
    }

    /** 憑證到期日當天的最後一刻（台北時間）。 */
    private static Instant expiresAt(String day) {
        return LocalDate.parse(day).plusDays(1).atStartOfDay(TAIPEI).toInstant().minusMillis(1);
    }

    /** IPv4 單一位址或 CIDR，最多 20 筆；重複的去掉。空白的項目回 400：只有空白時會變成清空、關掉來源 IP 檢查，多半是呼叫端寫錯。 */
    static List<String> validAllowlist(List<String> in) {
        Set<String> out = new LinkedHashSet<>();
        if (in != null) {
            for (String raw : in) {
                String v = raw == null ? "" : raw.strip();
                if (v.isEmpty()) throw new AdminException(400, "INVALID_REQUEST", "來源 IP 不能是空白；要關閉來源 IP 檢查請送空陣列。");
                if (!IPV4.matcher(v).matches()) throw new AdminException(400, "INVALID_REQUEST", "來源 IP 只收 IPv4 單一位址或 CIDR：" + v);
                try {
                    IpRange.parse(v);
                } catch (IllegalArgumentException e) {
                    throw new AdminException(400, "INVALID_REQUEST", "不是合法的 IPv4 或 CIDR：" + v);
                }
                out.add(v);
            }
        }
        if (out.size() > MAX_ALLOWLIST) throw new AdminException(400, "INVALID_REQUEST", "來源 IP 最多 " + MAX_ALLOWLIST + " 筆。");
        return new ArrayList<>(out);
    }

    private Map<String, Object> summary(InstitutionRow r, boolean hasUsableKey) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("code", r.code());
        m.put("name", r.name());
        m.put("taxId", r.taxId());
        m.put("contactName", r.contactName());
        m.put("contactEmail", r.contactEmail());
        m.put("contactPhone", r.contactPhone());
        m.put("note", r.note());
        m.put("displayStatus", displayStatus(r, hasUsableKey));
        m.put("suspendedAt", r.suspendedAt() == null ? null : r.suspendedAt().toString());
        m.put("suspendedBy", r.suspendedBy());
        m.put("suspendReason", r.suspendReason());
        m.put("certExpiresAt", r.certExpiresAt().toString());
        m.put("createdAt", r.createdAt().toString());
        m.put("updatedAt", r.updatedAt().toString());
        return m;
    }

    /** 待啟用／啟用中／客戶凍結／已停用。停用分兩種（誰做的）；沒停用的看有沒有可用或寬限中的 API Key。 */
    static String displayStatus(InstitutionRow r, boolean hasUsableKey) {
        if (r.status().equals("suspended")) return "institution".equals(r.suspendedBy()) ? "self-suspended" : "suspended";
        return hasUsableKey ? "active" : "pending";
    }

    private Map<String, Object> detailOf(InstitutionRow r) {
        Instant now = clock.instant();
        return detailOf(r, store.institutionsWithUsableKey(now), now);
    }

    private Map<String, Object> detailOf(InstitutionRow r, Map<String, Boolean> usable, Instant now) {
        Map<String, Object> m = summary(r, usable.getOrDefault(r.id(), false));
        Map<String, Object> cert = new LinkedHashMap<>();
        cert.put("fingerprint", r.certFingerprint());
        cert.put("subject", r.certSubject());
        cert.put("expiresAt", r.certExpiresAt().toString());
        cert.put("registeredAt", r.certRegisteredAt().toString());
        m.put("clientCert", cert);
        m.put("previousContactEmails", store.previousContacts(r.id(), now).stream().map(c -> {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("email", c.email());
            e.put("changedAt", c.changedAt().toString());
            e.put("notifyUntil", c.notifyUntil().toString());
            return e;
        }).toList());
        // 部署設定的冷卻期（整數小時，跟信裡的寫法同樣捨去不足 1 小時的部分）：後台的說明文字照實際設定顯示
        m.put("changeCooldownHours", cooldown.duration().toHours());
        m.put("ipAllowlist", store.allowlist(r.id()));
        m.put("ipAllowlistUpdatedAt", r.ipAllowlistUpdatedAt() == null ? null : r.ipAllowlistUpdatedAt().toString());
        List<AddressRow> addresses = store.addresses(r.id());
        m.put("addresses", addresses.stream().map(InstitutionAdminService::addressBody).toList());
        // 簽核鎖掛在目前的簽名地址上
        AddressRow active = addresses.stream().filter(a -> a.retiredAt() == null).findFirst().orElse(null);
        m.put("signLock", signLockBody(active == null ? new SignLockStore.Lock(SignLockStore.Policy.NONE, List.of()) : signLocks.lock(active.address())));
        m.put("apiKeys", store.keys(r.id()).stream().map(k -> keyBody(k, now)).toList());
        m.put("activationCodes", store.activationCodes(r.id()).stream().map(a -> activationBody(a, now)).toList());
        m.put("pendingChanges", PendingChangeService.views(pendingChanges.pending(r.id())));
        // 近 7 天含今天（台北日界）：6 天前的 00:00 到今天結束，與呼叫紀錄用 from／to 日期篩選的區間完全相同。
        // 起訖日一併回傳，後台顯示與「查看 API 呼叫紀錄」的預帶篩選都用這兩個值、不自己算。
        // 上界不能省：呼叫紀錄的時間由資料庫填，資料庫的時鐘比這裡快幾秒時，剛過午夜的那筆屬於明天、不在篩選裡。
        LocalDate to = LocalDate.ofInstant(now, TAIPEI);
        LocalDate from = to.minusDays(6);
        RecentCalls recent = store.recentCalls(r.id(),
            from.atStartOfDay(TAIPEI).toInstant(), to.plusDays(1).atStartOfDay(TAIPEI).toInstant());
        Map<String, Object> calls = new LinkedHashMap<>();
        calls.put("total", recent.total());
        calls.put("failed", recent.failed());
        calls.put("lastAt", recent.lastAt() == null ? null : recent.lastAt().toString());
        calls.put("from", from.toString());
        calls.put("to", to.toString());
        m.put("recentCalls", calls);
        return m;
    }

    /** 沒有設定過時為 {required: false, keys: [], updatedAt: null}；keys 只列未移除的，依登記時間排序（要求時每一個都要簽）。 */
    static Map<String, Object> signLockBody(SignLockStore.Lock lock) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("required", lock.policy().required());
        m.put("keys", lock.keys().stream().map(k -> {
            Map<String, Object> key = new LinkedHashMap<>();
            key.put("id", k.id());
            key.put("lockAddress", k.lockAddress());
            key.put("note", k.note());
            key.put("boundAt", k.boundAt().toString());
            return key;
        }).toList());
        m.put("updatedAt", lock.policy().updatedAt() == null ? null : lock.policy().updatedAt().toString());
        return m;
    }

    private static Map<String, Object> addressBody(AddressRow a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id());
        m.put("address", a.address());
        m.put("publicKey", a.publicKey());
        m.put("hsmKeyLabel", a.hsmKeyLabel());
        m.put("status", a.retiredAt() == null ? "active" : "retired");
        m.put("createdAt", a.createdAt().toString());
        m.put("retiredAt", a.retiredAt() == null ? null : a.retiredAt().toString());
        return m;
    }

    /** 寬限期已過的 Key 顯示為已撤銷（到期自動失效），與客戶 API 一致。 */
    private static Map<String, Object> keyBody(KeyRow k, Instant now) {
        boolean expired = ApiKeyGrace.ended(k.status(), k.graceUntil(), now);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", k.id());
        m.put("hint", k.hint());
        m.put("status", expired ? "revoked" : k.status());
        m.put("createdBy", k.createdBy());
        m.put("createdAt", k.createdAt().toString());
        m.put("graceUntil", expired || k.graceUntil() == null ? null : k.graceUntil().toString());
        m.put("revokedAt", expired ? k.graceUntil().toString() : k.revokedAt() == null ? null : k.revokedAt().toString());
        m.put("revokedBy", expired ? "system" : k.revokedBy());
        m.put("lastUsedAt", k.lastUsedAt() == null ? null : k.lastUsedAt().toString());
        return m;
    }

    /** 效期從開始能用的時間起算（重發的啟用碼要等冷卻期）。 */
    private static Map<String, Object> activationBody(ActivationRow a, Instant now) {
        Instant from = a.usableFrom() == null ? a.createdAt() : a.usableFrom();
        Instant expires = from.plus(ActivationCodes.TTL);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id());
        m.put("hint", a.hint());
        m.put("status", a.status().equals("pending") && expires.isBefore(now) ? "expired" : a.status());
        m.put("createdBy", a.createdBy());
        m.put("createdAt", a.createdAt().toString());
        m.put("usableFrom", from.toString());
        m.put("expiresAt", expires.toString());
        m.put("activatedAt", a.activatedAt() == null ? null : a.activatedAt().toString());
        return m;
    }

    private static String shortFingerprint(String hex) {
        return hex.substring(0, 16);
    }
}
