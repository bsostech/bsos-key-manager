package tw.bsos.hsmsigning.admin;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.InstitutionRow;
import tw.bsos.hsmsigning.api.Ids;
import tw.bsos.hsmsigning.change.PendingChangeStore;
import tw.bsos.hsmsigning.change.PendingChangeStore.Change;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.db.RowLockTimeoutException;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailService.Fact;
import tw.bsos.hsmsigning.mail.SecurityEvent;
import tw.bsos.hsmsigning.security.ChangeCooldown;
import tw.bsos.hsmsigning.signlock.SignLockStore;
import tw.bsos.hsmsigning.signlock.SignLockStore.Key;
import tw.bsos.hsmsigning.signlock.SignLockStore.Lock;

/**
 * 冷卻期：管理員一個人就能做、做完可能讓別人拿到客戶簽名能力的變更（換客戶端憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址），
 * 不當下生效：先登記一筆待生效的變更、寄「待生效變更通知」給客戶，冷卻期（{@link ChangeCooldown}）過了才生效。
 * 結束的方式有三種：時間到由排程套用（{@link #applyDue}）、客戶用 API 提早同意（api.ChangeApprovalService 呼叫 {@link #applyLocked}）、
 * 管理員在後台取消（{@link #cancel}）。客戶不能用 API 拒絕。
 * <p>
 * 套用時重新檢查一次條件（簽名地址還是同一個、新憑證沒被別家登記、移除後還留得下簽核鎖位址），不成立就結案為 failed、寫操作紀錄，不硬套。
 * 取消（含被新的同類變更取代）與結案為 failed 時寄「變更未生效通知」，收件人跟「待生效變更通知」相同（都是安全通知）。
 * 套用、取消都在交易內先鎖客戶列，跟其他客戶操作排成一個一個做；結案的 UPDATE 只從 pending 轉出，多個實例同時跑也只套用一次。
 */
@Service
public class PendingChangeService {
    private static final Logger LOG = LoggerFactory.getLogger(PendingChangeService.class);
    static final String APPROVAL_HEADER = "Key Manager change approval";
    /** 系統套用時寫進操作紀錄的「管理員」：沒有登入的人，來源 IP 也沒有。 */
    static final String SYSTEM = "system";
    private static final int DUE_BATCH = 50;
    /** 結案時寫進 close_note 的說明（也用在操作紀錄與通知信）；結束的原因另存代碼在 close_reason，不靠這些字分辨。 */
    static final String NOTE_COOLDOWN = "冷卻期到期";
    static final String NOTE_APPROVED = "客戶提早同意";
    static final String NOTE_CANCELLED = "管理員取消";
    static final String NOTE_SUPERSEDED_ACTIVATION = "被新的啟用碼取代";

    /**
     * 結束原因的代碼，結案時寫進 close_reason，已結束的變更列表直接讀它。生效兩種、取消兩種，
     * 沒有生效的是套用時哪個條件不成立（{@link Failure}）。改代碼要一起改 migration 的 ck_pending_change_close_reason。
     */
    static final String REASON_COOLDOWN_ELAPSED = "cooldown-elapsed";
    static final String REASON_INSTITUTION_APPROVED = "institution-approved";
    static final String REASON_ADMIN_CANCELLED = "admin-cancelled";
    static final String REASON_SUPERSEDED = "superseded";

    /** 套用時不成立的條件：reason 寫進 close_reason，note 寫進 close_note、操作紀錄與「變更未生效通知」。 */
    record Failure(String reason, String note) {}
    static final Failure ADDRESS_CHANGED = new Failure("address-changed", "簽名地址已變更");
    static final Failure CERT_FINGERPRINT_IN_USE = new Failure("cert-fingerprint-in-use", "新憑證的指紋已登記在另一家客戶");
    static final Failure ACTIVATION_CODE_UNUSABLE = new Failure("activation-code-unusable", "啟用碼已作廢或已使用");
    static final Failure LOCK_KEY_ALREADY_REMOVED = new Failure("lock-key-already-removed", "簽核鎖位址已移除");
    static final Failure LOCK_KEY_LAST_REQUIRED = new Failure("lock-key-last-required", "簽名地址要求簽核鎖，至少要留一個簽核鎖位址");

    private final PendingChangeStore changes;
    private final InstitutionAdminStore store;
    private final SignLockStore signLocks;
    private final AdminStore adminStore;
    private final AdminGate gate;
    private final MailService mail;
    private final ChangeCooldown cooldown;
    private final InstitutionLock lock;
    private final Clock clock;
    private final TransactionTemplate tx;

    PendingChangeService(PendingChangeStore changes, InstitutionAdminStore store, SignLockStore signLocks, AdminStore adminStore, AdminGate gate,
                         MailService mail, ChangeCooldown cooldown, InstitutionLock lock, Clock clock, TransactionTemplate tx) {
        this.changes = changes;
        this.store = store;
        this.signLocks = signLocks;
        this.adminStore = adminStore;
        this.gate = gate;
        this.mail = mail;
        this.cooldown = cooldown;
        this.lock = lock;
        this.clock = clock;
        this.tx = tx;
    }

    /** 新憑證的內容（只有換憑證用得到）。 */
    record NewCert(String fingerprint, String subject, Instant expiresAt) {}

    /**
     * 登記一筆待生效的變更並寄通知：要在交易內、客戶列已鎖定時呼叫（跟觸發它的後台操作同一個交易，操作回滾就不會留下）。
     * approvalDetails 是提早同意時簽核鎖要簽的文字裡、描述變更內容的那幾行（見 {@link #approvalMessage}），跟變更一起存下、之後不改。
     * 回傳登記的變更，呼叫端用它的編號與生效時間寫操作紀錄。
     */
    Change schedule(Principal p, InstitutionRow inst, String kind, String summary, List<String> approvalDetails, String address, String targetId, NewCert cert,
                    Instant now) {
        Instant effective = now.plus(cooldown.duration());
        String id = Ids.newId("chg");
        Change c = new Change(id, inst.id(), kind, "pending", summary, address, targetId,
            cert == null ? null : cert.fingerprint(), cert == null ? null : cert.subject(), cert == null ? null : cert.expiresAt(),
            p.username(), now, effective, null, null, null, null, approvalMessage(inst.code(), id, approvalDetails));
        changes.insert(c);
        mail.generate(SecurityEvent.CHANGE_PENDING, inst.id(), now, Map.of("變更內容", summary, "變更編號", c.id(),
            "時間", MailService.taipeiTime(now), "生效時間", MailService.taipeiTime(effective)), pendingFacts(c, inst));
        return c;
    }

    /** 待生效變更通知的事件摘要：變更內容、編號、生效時間，加上這種變更牽涉的憑證指紋或地址。 */
    private List<Fact> pendingFacts(Change c, InstitutionRow inst) {
        List<Fact> facts = new ArrayList<>(List.of(new Fact("變更內容", c.summary()), new Fact("變更編號", c.id()),
            new Fact("生效時間", MailService.taipeiTime(c.effectiveAt()))));
        addChangeFacts(facts, c, inst);
        return facts;
    }

    /** 變更未生效通知的事件摘要：變更內容、編號、原定的生效時間、原因，加上跟待生效變更通知相同的憑證指紋或地址。 */
    private List<Fact> notAppliedFacts(Change c, InstitutionRow inst, String reason) {
        List<Fact> facts = new ArrayList<>(List.of(new Fact("變更內容", c.summary()), new Fact("變更編號", c.id()),
            new Fact("原定生效時間", MailService.taipeiTime(c.effectiveAt())), new Fact("原因", reason)));
        addChangeFacts(facts, c, inst);
        return facts;
    }

    /** 這種變更牽涉的憑證指紋或地址（待生效變更通知與變更未生效通知共用）。 */
    private void addChangeFacts(List<Fact> facts, Change c, InstitutionRow inst) {
        switch (c.kind()) {
            case PendingChangeStore.CERT_REPLACE -> {
                facts.add(new Fact("目前的憑證指紋（SHA-256）", MailService.formatFingerprint(inst.certFingerprint())));
                facts.add(new Fact("新憑證指紋（SHA-256）", MailService.formatFingerprint(c.certFingerprint())));
                facts.add(new Fact("新憑證到期日", taipeiDay(c.certExpiresAt())));
            }
            case PendingChangeStore.SIGN_LOCK_DISABLE -> facts.add(new Fact("簽名地址", c.address()));
            case PendingChangeStore.SIGN_LOCK_KEY_REMOVE -> {
                facts.add(new Fact("簽名地址", c.address()));
                signLocks.lock(c.address()).keys().stream().filter(k -> k.id().equals(c.targetId())).findFirst()
                    .ifPresent(k -> facts.add(new Fact("要移除的簽核鎖位址", k.lockAddress())));
            }
            default -> { }
        }
    }

    private static String taipeiDay(Instant t) {
        return t.atZone(java.time.ZoneId.of("Asia/Taipei")).toLocalDate().toString();
    }

    /** 這家客戶有沒有同一種、同一個對象的變更還在等生效（要在客戶列已鎖定時呼叫）。 */
    boolean hasPending(String institutionId, String kind, String targetId) {
        return changes.pending(institutionId).stream().anyMatch(c -> c.kind().equals(kind) && (targetId == null || targetId.equals(c.targetId())));
    }

    List<Change> pending(String institutionId) {
        return changes.pending(institutionId);
    }

    /** 寫進操作紀錄的那一句：「冷卻期 24 小時，2026-10-31 18:00:30 生效（變更編號 chg_…）」。 */
    String scheduledNote(Change c) {
        return "冷卻期 " + cooldown.label() + "，" + MailService.taipeiTime(c.effectiveAt()) + " 生效（變更編號 " + c.id() + "）";
    }

    /**
     * 排程：生效時間到了的變更逐筆套用，每筆自己一個交易；一筆失敗不影響其他筆（留著下一輪再試）。
     * 一批 {@value #DUE_BATCH} 筆，套完再拿下一批，直到沒有新的可以套用。回傳套用（含結案為 failed）的筆數。
     */
    public int applyDue() {
        Instant now = clock.instant();
        int done = 0;
        Set<String> tried = new HashSet<>();
        while (true) {
            List<Change> batch = changes.due(now, DUE_BATCH + tried.size()).stream().filter(c -> !tried.contains(c.id())).toList();
            if (batch.isEmpty()) return done;
            for (Change due : batch) {
                tried.add(due.id());
                if (applyOne(due, now)) done++;
            }
        }
    }

    private boolean applyOne(Change due, Instant now) {
        try {
            Boolean applied = tx.execute(s -> {
                lock.lock(due.institutionId());
                Change cur = changes.find(due.id());
                if (cur == null || !cur.pending() || cur.effectiveAt().isAfter(now)) return false;
                applyLocked(cur, now, SYSTEM);
                return true;
            });
            return Boolean.TRUE.equals(applied);
        } catch (RowLockTimeoutException e) {
            LOG.info("客戶列鎖等不到，下一輪再套用：{}", due.id());
        } catch (RuntimeException e) {
            LOG.error("套用待生效的變更失敗：{}", due.id(), e);
        }
        return false;
    }

    /**
     * 套用一筆待生效的變更：要在交易內、客戶列已鎖定、確認它還是 pending 之後呼叫。by 是 {@link #SYSTEM}（冷卻期到了）或
     * institution（客戶提早同意）。條件不成立時結案為 failed、寫一筆失敗的操作紀錄，不丟例外：客戶的同意本身是成功的。
     * 回傳結案的狀態（applied 或 failed）。
     */
    public String applyLocked(Change c, Instant now, String by) {
        InstitutionRow inst = store.find(c.institutionId());
        boolean elapsed = by.equals(SYSTEM);
        String why = elapsed ? NOTE_COOLDOWN : NOTE_APPROVED;
        Failure failure = switch (c.kind()) {
            case PendingChangeStore.CERT_REPLACE -> applyCert(c, inst, now, why);
            case PendingChangeStore.ACTIVATION_REISSUE -> applyActivation(c, inst, now, why);
            case PendingChangeStore.SIGN_LOCK_DISABLE -> applyLockDisable(c, inst, now, why);
            case PendingChangeStore.SIGN_LOCK_KEY_REMOVE -> applyKeyRemove(c, inst, now, why);
            default -> throw new IllegalStateException("不認得的變更種類：" + c.kind());
        };
        if (failure != null) {
            fail(c, inst, why, failure, "生效時條件已不成立（" + failure.note() + "）", now, by);
            return "failed";
        }
        if (!changes.close(c.id(), "applied", elapsed ? REASON_COOLDOWN_ELAPSED : REASON_INSTITUTION_APPROVED, now, by, why)) throw new IllegalStateException("待生效的變更已結案：" + c.id());
        return "applied";
    }

    /** 結案為 failed：寫一筆失敗的操作紀錄、寄「變更未生效通知」。要在交易內、客戶列已鎖定時呼叫。 */
    private void fail(Change c, InstitutionRow inst, String why, Failure failure, String reason, Instant now, String by) {
        if (!changes.close(c.id(), "failed", failure.reason(), now, by, failure.note())) throw new IllegalStateException("待生效的變更已結案：" + c.id());
        systemLog(actionOf(c), inst, "待生效的變更沒有生效（變更編號 " + c.id() + "，" + why + "）：" + c.summary() + "；原因：" + failure.note(), "failed");
        notApplied(SecurityEvent.CHANGE_FAILED, c, inst, "結案", reason, now);
    }

    /**
     * 客戶用重發的啟用碼完成啟用（api.ActivationService，要在交易內、客戶列已鎖定時呼叫）。
     * 啟用碼要等冷卻期過了、或客戶提早同意之後才能用；提早同意的那筆早已結案，所以還在等的只會是「冷卻期過了、排程還沒輪到」的那筆
     * （排程每 30 秒一輪）。在這裡結案為 applied，操作紀錄跟排程套用時一樣。不然排程之後會看到啟用碼已經用掉，
     * 把變更結案為 failed，還寄「變更未生效通知」給剛啟用成功的客戶。
     */
    public void activationUsed(String institutionId, String activationCodeId, Instant now) {
        for (Change c : changes.pending(institutionId)) {
            if (!c.kind().equals(PendingChangeStore.ACTIVATION_REISSUE) || !activationCodeId.equals(c.targetId())) continue;
            String why = NOTE_COOLDOWN;
            if (!changes.close(c.id(), "applied", REASON_COOLDOWN_ELAPSED, now, SYSTEM, why)) throw new IllegalStateException("待生效的變更已結案：" + c.id());
            systemLog(AdminAction.ACTIVATION_CODE_ISSUE, store.find(institutionId), "待生效的變更生效（變更編號 " + c.id() + "，" + why + "）：" + c.summary(), "ok");
        }
    }

    /**
     * 簽名地址換掉時（InstitutionAdminService 變更地址，要在交易內、客戶列已鎖定時呼叫）：舊地址上還在等的簽核鎖變更
     * （關閉簽核鎖、移除簽核鎖位址）生效時一定不成立，當下就結案為 failed、寫失敗的操作紀錄、寄「變更未生效通知」，
     * 不留到冷卻期結束；也不轉到新地址，新地址照舊沿用複製過去的簽核鎖設定。
     */
    void failSignLockChanges(InstitutionRow inst, String oldAddress, Instant now) {
        for (Change c : changes.pending(inst.id())) {
            boolean signLock = c.kind().equals(PendingChangeStore.SIGN_LOCK_DISABLE) || c.kind().equals(PendingChangeStore.SIGN_LOCK_KEY_REMOVE);
            if (!signLock || !oldAddress.equals(c.address())) continue;
            fail(c, inst, "簽名地址變更", ADDRESS_CHANGED, "簽名地址已變更，這筆變更不會套用到新的簽名地址", now, SYSTEM);
        }
    }

    private Failure applyCert(Change c, InstitutionRow inst, Instant now, String why) {
        if (store.certFingerprintInUse(c.certFingerprint(), inst.id())) return CERT_FINGERPRINT_IN_USE;
        store.updateCert(inst.id(), c.certFingerprint(), c.certSubject(), c.certExpiresAt(), now);
        String day = taipeiDay(c.certExpiresAt());
        systemLog(AdminAction.CLIENT_CERT_REPLACE, inst, "待生效的變更生效（變更編號 " + c.id() + "，" + why + "）：" + c.summary(), "ok");
        String newFp = MailService.formatFingerprint(c.certFingerprint());
        // inst 是換之前讀的：舊憑證指紋
        mail.generate(SecurityEvent.CERT_CHANGED, inst.id(), now, Map.of("憑證指紋", newFp, "到期日", day, "時間", MailService.taipeiTime(now)),
            List.of(new Fact("新憑證指紋（SHA-256）", newFp), new Fact("新憑證到期日", day),
                new Fact("舊憑證指紋（SHA-256，已不接受）", MailService.formatFingerprint(inst.certFingerprint())),
                new Fact("生效方式", why + "（變更編號 " + c.id() + "）")));
        return null;
    }

    /** 重發的啟用碼：提早同意時從現在起可用（效期從現在起算）；時間到就本來就可用了，只結案。 */
    private Failure applyActivation(Change c, InstitutionRow inst, Instant now, String why) {
        if (!store.activationPending(c.targetId())) return ACTIVATION_CODE_UNUSABLE;
        store.makeActivationUsable(c.targetId(), now);
        systemLog(AdminAction.ACTIVATION_CODE_ISSUE, inst, "待生效的變更生效（變更編號 " + c.id() + "，" + why + "）：" + c.summary(), "ok");
        return null;
    }

    private Failure applyLockDisable(Change c, InstitutionRow inst, Instant now, String why) {
        if (!c.address().equals(changes.activeAddress(inst.id()))) return ADDRESS_CHANGED;
        Lock current = signLocks.lock(c.address());
        if (current.policy().required()) signLocks.savePolicy(c.address(), false, now, SYSTEM);
        systemLog(AdminAction.SIGN_LOCK_DISABLE, inst, "待生效的變更生效（變更編號 " + c.id() + "，" + why + "）：" + c.summary(), "ok");
        lockMail(inst, c.address(), "關閉簽核鎖", SignLockAdminService.lockAddresses(current), now);
        return null;
    }

    private Failure applyKeyRemove(Change c, InstitutionRow inst, Instant now, String why) {
        if (!c.address().equals(changes.activeAddress(inst.id()))) return ADDRESS_CHANGED;
        Lock current = signLocks.lock(c.address());
        Key key = current.keys().stream().filter(k -> k.id().equals(c.targetId())).findFirst().orElse(null);
        if (key == null) return LOCK_KEY_ALREADY_REMOVED;
        if (current.policy().required() && current.keys().size() <= 1) return LOCK_KEY_LAST_REQUIRED;
        signLocks.removeKey(c.address(), key.id(), now);
        signLocks.savePolicy(c.address(), current.policy().required(), now, SYSTEM);
        systemLog(AdminAction.SIGN_LOCK_KEY_REMOVE, inst, "待生效的變更生效（變更編號 " + c.id() + "，" + why + "）：" + c.summary(), "ok");
        lockMail(inst, c.address(), c.summary(), new Fact("移除的簽核鎖位址", key.lockAddress()), now);
        return null;
    }

    /**
     * 管理員取消一筆待生效的變更（要再驗密碼）。重發啟用碼的取消會作廢那組啟用碼；當初撤銷的 API Key 不會回來。
     * 不在等生效（已生效、已取消）回 409 CHANGE_NOT_PENDING；不是這家客戶的回 404。
     */
    void cancel(Principal p, String institutionId, String changeId, String password) {
        InstitutionRow before = store.find(institutionId);
        if (before == null) throw new AdminException(404, "INSTITUTION_NOT_FOUND", "客戶不存在。");
        Change first = changes.find(changeId);
        if (first == null || !first.institutionId().equals(institutionId)) throw notFound();
        gate.requirePassword(p, password, AdminAction.PENDING_CHANGE_CANCEL, institutionId, before.name());
        Instant now = clock.instant();
        try {
            tx.executeWithoutResult(s -> {
                lock.lock(institutionId);
                InstitutionRow cur = store.find(institutionId);
                Change c = changes.find(changeId);
                if (!c.pending()) throw new AdminException(409, "CHANGE_NOT_PENDING", "這筆變更已經" + closedLabel(c) + "，不能取消。");
                if (c.kind().equals(PendingChangeStore.ACTIVATION_REISSUE)) store.supersedeActivation(c.targetId());
                changes.close(c.id(), "cancelled", REASON_ADMIN_CANCELLED, now, p.username(), NOTE_CANCELLED);
                notApplied(SecurityEvent.CHANGE_CANCELLED, c, cur, "取消", "服務窗口取消了這筆變更" + (c.kind().equals(PendingChangeStore.ACTIVATION_REISSUE) ? "，這組啟用碼已作廢" : ""), now);
                adminStore.insertAdminLog(p.username(), p.displayName(), AdminAction.PENDING_CHANGE_CANCEL, cur.id(), cur.name(),
                    c.summary() + "（變更編號 " + c.id() + "）" + (c.kind().equals(PendingChangeStore.ACTIVATION_REISSUE) ? "；啟用碼作廢，已撤銷的 API Key 不會恢復" : ""),
                    p.ip(), "ok");
            });
        } catch (RowLockTimeoutException e) {
            throw new AdminException(503, "CONCURRENT_OPERATION", "這家客戶的另一個操作正在處理，請稍後重試。").retryAfter(5);
        }
    }

    /**
     * 被同種的新變更取代（例如再重發一次啟用碼）：結案為 cancelled、寫一筆取消的操作紀錄、寄「變更未生效通知」。
     * 要在交易內、客戶列已鎖定時呼叫。
     */
    void supersede(Principal p, InstitutionRow inst, Change c, Instant now, String note) {
        changes.close(c.id(), "cancelled", REASON_SUPERSEDED, now, p.username(), note);
        adminStore.insertAdminLog(p.username(), p.displayName(), AdminAction.PENDING_CHANGE_CANCEL, inst.id(), inst.name(),
            c.summary() + "（變更編號 " + c.id() + "）；" + note + "，自動取消", p.ip(), "ok");
        notApplied(SecurityEvent.CHANGE_CANCELLED, c, inst, "取消", "服務窗口重新辦理了同一種變更，這筆" + note + "（新的一筆另有通知）", now);
    }

    /** 變更未生效通知：event 是取消（管理員取消、被新的同類變更取代）或沒有生效（生效時條件已不成立）。 */
    private void notApplied(SecurityEvent event, Change c, InstitutionRow inst, String result, String reason, Instant now) {
        mail.generate(event, c.institutionId(), now, Map.of("變更內容", c.summary(), "變更編號", c.id(), "結果", result, "原因", reason,
            "時間", MailService.taipeiTime(now)), notAppliedFacts(c, inst, reason));
    }

    /**
     * 客戶詳情裡的 pendingChanges：還在等生效的變更。address 與 targetId 給後台標出哪個簽名地址、哪一把簽核鎖位址正在等
     * （簽核鎖變更才有 address；移除簽核鎖位址的 targetId 是那一把的編號，重發啟用碼的是啟用碼的編號，其他為 null）。
     */
    static List<Map<String, Object>> views(List<Change> pending) {
        return pending.stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("kind", c.kind());
            m.put("summary", c.summary());
            m.put("address", c.address());
            m.put("targetId", c.targetId());
            m.put("requestedBy", c.requestedBy());
            m.put("requestedAt", c.requestedAt().toString());
            m.put("effectiveAt", c.effectiveAt().toString());
            m.put("approvalMessage", c.approvalMessage());
            return m;
        }).toList();
    }

    /**
     * 已結束的變更（後台客戶詳情的「已結束的變更」）：結束時間新的在前。status 是 applied、cancelled、failed；
     * reason 是結案時寫下的結束原因代碼（見 {@link #REASON_COOLDOWN_ELAPSED} 與 {@link Failure}），note 是結案時記下的說明。
     */
    List<Map<String, Object>> ended(String institutionId) {
        return changes.ended(institutionId).stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("kind", c.kind());
            m.put("summary", c.summary());
            m.put("requestedBy", c.requestedBy());
            m.put("requestedAt", c.requestedAt().toString());
            m.put("effectiveAt", c.effectiveAt().toString());
            m.put("status", c.status());
            m.put("reason", c.closeReason());
            m.put("closedAt", c.closedAt().toString());
            m.put("closedBy", c.closedBy());
            m.put("note", c.closeNote());
            return m;
        }).toList();
    }

    /**
     * 客戶提早同意時，簽核鎖要簽的文字（EIP-191 personal_sign，UTF-8）：以 \n 分隔、沒有結尾換行。前三行是標頭、客戶編號與變更編號，
     * 之後是變更內容（Action 加上新憑證指紋、簽名地址、要移除的簽核鎖位址等），讓簽的人看得出自己同意的是什麼。
     * 登記變更時算好存進 pending_change.approval_message，驗簽就比對那一份；變更編號不會重複，簽過的文字拿去同意別筆不會過。
     */
    static String approvalMessage(String customerCode, String changeId, List<String> details) {
        StringBuilder m = new StringBuilder(APPROVAL_HEADER).append("\nCustomer: ").append(customerCode).append("\nChange: ").append(changeId);
        for (String line : details) m.append('\n').append(line);
        return m.toString();
    }

    /** 換客戶端憑證：新憑證的 SHA-256 指紋（大寫十六進位、不含冒號）。 */
    static List<String> certDetails(String fingerprint) {
        return List.of("Action: replace client certificate", "New certificate SHA-256: " + fingerprint);
    }

    /** 重發啟用碼：新啟用碼的末 4 碼（跟後台與信裡的提示碼一樣）。 */
    static List<String> activationDetails(String codeLast4) {
        return List.of("Action: reissue activation code", "New activation code ends with: " + codeLast4);
    }

    /** 關閉簽核鎖：哪一個簽名地址。 */
    static List<String> lockDisableDetails(String address) {
        return List.of("Action: turn off sign lock", "Signing address: " + address);
    }

    /** 移除簽核鎖位址：哪一個簽名地址、移除哪一把。 */
    static List<String> keyRemoveDetails(String address, String lockAddress) {
        return List.of("Action: remove sign lock address", "Signing address: " + address, "Sign lock address: " + lockAddress);
    }

    private void lockMail(InstitutionRow inst, String address, String changes, Fact lockFact, Instant now) {
        mail.generate(SecurityEvent.SIGN_LOCK_CHANGED, inst.id(), now, Map.of("簽名地址", address, "變更內容", changes, "時間", MailService.taipeiTime(now)),
            SignLockAdminService.lockFacts(address, changes, lockFact));
    }

    private void systemLog(AdminAction action, InstitutionRow inst, String detail, String result) {
        adminStore.insertAdminLog(SYSTEM, "系統", action, inst.id(), inst.name(), detail, "-", result);
    }

    private static AdminAction actionOf(Change c) {
        return switch (c.kind()) {
            case PendingChangeStore.CERT_REPLACE -> AdminAction.CLIENT_CERT_REPLACE;
            case PendingChangeStore.ACTIVATION_REISSUE -> AdminAction.ACTIVATION_CODE_ISSUE;
            case PendingChangeStore.SIGN_LOCK_DISABLE -> AdminAction.SIGN_LOCK_DISABLE;
            default -> AdminAction.SIGN_LOCK_KEY_REMOVE;
        };
    }

    private static String closedLabel(Change c) {
        return switch (c.status()) {
            case "applied" -> "生效";
            case "cancelled" -> "取消";
            default -> "結案（沒有生效）";
        };
    }

    private static AdminException notFound() {
        return new AdminException(404, "CHANGE_NOT_FOUND", "找不到這筆待生效的變更。");
    }
}
