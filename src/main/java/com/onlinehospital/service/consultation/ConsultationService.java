package com.onlinehospital.service.consultation;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.ConsultationEvent;
import com.onlinehospital.domain.entity.Schedule;
import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.ConsultationStatus;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.repository.AppointmentRepository;
import com.onlinehospital.repository.ConsultationEventRepository;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.ScheduleRepository;
import com.onlinehospital.security.CurrentUser;
import com.onlinehospital.service.slot.AppointmentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 问诊的创建与读写入口。状态推进一律委派给 {@link ConsultationTransitionService} ——
 * 这个类里没有一处直接写 {@code consultation.status}。
 *
 * 准入判定（谁能看、谁能动）集中在这里，控制器只做参数绑定。
 * 判定放在控制器里看起来更短，但那是把「谁能做什么」散到 HTTP 层：
 * 换一个调用入口（任务、消息消费）就绕过去了，而且绕过去时没有任何迹象。
 */
@Service
public class ConsultationService {

    private static final Logger log = LoggerFactory.getLogger(ConsultationService.class);

    private final ConsultationRepository consultationRepository;
    private final ConsultationEventRepository eventRepository;
    private final AppointmentRepository appointmentRepository;
    private final ScheduleRepository scheduleRepository;
    private final ConsultationTransitionService transitionService;
    private final AppointmentService appointmentService;

    public ConsultationService(ConsultationRepository consultationRepository,
                               ConsultationEventRepository eventRepository,
                               AppointmentRepository appointmentRepository,
                               ScheduleRepository scheduleRepository,
                               ConsultationTransitionService transitionService,
                               AppointmentService appointmentService) {
        this.consultationRepository = consultationRepository;
        this.eventRepository = eventRepository;
        this.appointmentRepository = appointmentRepository;
        this.scheduleRepository = scheduleRepository;
        this.transitionService = transitionService;
        this.appointmentService = appointmentService;
    }

    /**
     * 由一张已付款的挂号单发起问诊。
     *
     * <b>一次请求发两条事件</b>（CREATED 与 ASSIGNED）。之所以不在中间停一下等人来「分诊」：
     * 挂号时就选定了医生，问诊行的 doctor_id 出生即有值，再设一个「等分配」的空窗期
     * 只会让状态与数据对不上（状态是 CREATED「尚未分配医生」，而行上已经有医生了）。
     * CREATED 因此是**事务内的瞬时状态**，从外部只看得到 WAITING。
     * 事件流里两条都在，重算照样能算出 WAITING —— 这正是把它记成两条事件而不是一条的意义。
     *
     * 幂等锚点是 {@code uk_consult_appointment}：同一次预约发起两次，第二次返回已有问诊。
     * 先查一次是为了让正常路径不报错；并发窗口由唯一索引兜住（见 catch 那段）。
     */
    @Transactional
    public Consultation create(Long appointmentId, Long patientId, String chiefComplaint) {
        Appointment appointment = appointmentService.require(appointmentId, patientId);

        Optional<Consultation> existing = consultationRepository.findByAppointmentId(appointmentId);
        if (existing.isPresent()) {
            log.debug("该预约已有问诊，直接返回 appointmentId={} consultationId={}",
                    appointmentId, existing.get().getId());
            return existing.get();
        }

        if (appointment.getStatus() != AppointmentStatus.BOOKED) {
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    String.format("挂号单当前为 %s，只有已付款的挂号单可以发起问诊", appointment.getStatus()));
        }

        // 科室取自排班而不是医生档案：这张单当时是在那个排班的上下文里挂的，
        // 医生后来转科了也不该改写这次问诊归属的科室 —— 病历要的是当时的事实。
        Long departmentId = scheduleRepository.findById(appointment.getScheduleId())
                .map(Schedule::getDepartmentId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "排班不存在"));

        Consultation consultation = new Consultation();
        consultation.setAppointmentId(appointmentId);
        consultation.setPatientId(appointment.getPatientId());
        consultation.setDoctorId(appointment.getDoctorId());
        consultation.setDepartmentId(departmentId);
        consultation.setStatus(ConsultationStatus.CREATED);
        consultation.setChiefComplaint(chiefComplaint);
        consultation.setLastSeq(0L);

        Consultation saved;
        try {
            saved = consultationRepository.saveAndFlush(consultation);
        } catch (DataIntegrityViolationException ex) {
            // 先查后插之间的窗口。**必须抛，不能 return** —— 异常已经让本事务进入回滚态，
            // 在这里 return 一个刚查出来的对象，提交时会被 UnexpectedRollbackException 顶成 500，
            // 把一次正常的并发重复提交伪装成服务器故障。
            throw new BizException(ErrorCode.CONFLICT, "该预约已创建问诊，请刷新后查看");
        }

        CurrentUser patient = new CurrentUser(patientId, UserRole.PATIENT);
        transitionService.apply(saved.getId(), ConsultationEventType.CREATED,
                Map.of("appointmentId", appointmentId), patient);
        // 系统事件：分配医生不是某个人的操作，actor 落 NULL 而不是伪造一个用户
        transitionService.apply(saved.getId(), ConsultationEventType.ASSIGNED,
                Map.of("appointmentId", appointmentId, "doctorId", appointment.getDoctorId()), null);

        int affected = appointmentRepository.compareAndSetStatus(
                appointmentId, AppointmentStatus.BOOKED, AppointmentStatus.CONSULTING);
        if (affected == 0) {
            throw new BizException(ErrorCode.CONCURRENT_MODIFICATION, "挂号单状态已变化，请刷新后重试");
        }

        log.info("问诊已创建 consultationId={} appointmentId={} doctorId={}",
                saved.getId(), appointmentId, appointment.getDoctorId());
        return refresh(saved.getId());
    }

    /** 医生接诊：WAITING → IN_PROGRESS。 */
    public ConsultationTransitionService.TransitionResult join(Long consultationId, CurrentUser actor) {
        requireRole(actor, UserRole.DOCTOR);
        Consultation consultation = require(consultationId);
        requireAssignedDoctor(consultation, actor);

        ConsultationTransitionService.TransitionResult result = transitionService.apply(
                consultationId, ConsultationEventType.DOCTOR_JOINED, Map.of(), actor);
        // 时长统计读的是投影上的 started_at，它由 CAS 在同一句里写入（见 ConsultationRepository）
        log.info("医生接诊 consultationId={} doctorId={}", consultationId, actor.userId());
        return result;
    }

    /**
     * 取消问诊。患者本人、接诊医生、管理员都可以。
     *
     * <b>取消不归还号源。</b>号源是「这次就诊占的席位」，挂号付款那一刻就已经用掉了；
     * 取消退的是钱，不是号。把它还回去等于让同一个人用一次挂号占两次席位。
     * 挂号单本身置为 CANCELLED —— 它确实终结了，而 {@code holdsSlot()} 也随之变 false。
     */
    @Transactional
    public ConsultationTransitionService.TransitionResult cancel(Long consultationId,
                                                                 CurrentUser actor,
                                                                 String reason) {
        Consultation consultation = requireVisible(consultationId, actor);

        ConsultationTransitionService.TransitionResult result = transitionService.apply(
                consultationId, ConsultationEventType.CANCELLED,
                Map.of("reason", reason == null ? "用户取消" : reason), actor);

        appointmentRepository.compareAndSetStatus(
                consultation.getAppointmentId(), AppointmentStatus.CONSULTING, AppointmentStatus.CANCELLED);

        log.info("问诊已取消 consultationId={} by={}/{}", consultationId, actor.userId(), actor.role());
        return result;
    }

    public List<Consultation> mine(Long patientId) {
        return consultationRepository.findByPatientIdOrderByCreatedAtDesc(patientId);
    }

    /**
     * 医生的待接诊队列。
     *
     * 只给 WAITING 的 —— IN_PROGRESS 及之后的属于「进行中」，医生要看的是另一份列表。
     * 把两者混在一起返回会让「接诊」按钮出现在已经接诊过的单子上，
     * 而那个按钮点下去只会得到一句「当前状态不允许该操作」。
     */
    public List<Consultation> waitingFor(Long doctorId) {
        return consultationRepository.findByDoctorIdAndStatusOrderByCreatedAtAsc(
                doctorId, ConsultationStatus.WAITING);
    }

    public List<ConsultationEvent> timeline(Long consultationId, CurrentUser actor) {
        requireVisible(consultationId, actor);
        return eventRepository.findByConsultationIdOrderBySeqAsc(consultationId);
    }

    public ConsultationTransitionService.ProjectionCheck verify(Long consultationId, CurrentUser actor) {
        requireVisible(consultationId, actor);
        return transitionService.verifyProjection(consultationId);
    }

    public Consultation require(Long consultationId) {
        return consultationRepository.findById(consultationId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "问诊不存在"));
    }

    /**
     * 可见性判定：患者本人 / 接诊医生 / 管理员。
     *
     * 药师不在这里 —— 他通过处方这一侧进入，那条链有自己的校验。
     * 把药师放进来会让「谁能看完整问诊记录」这件事失去边界，
     * 而问诊记录里有患者主动描述的、与本次用药无关的内容。
     */
    public Consultation requireVisible(Long consultationId, CurrentUser actor) {
        Consultation consultation = require(consultationId);
        if (actor == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        if (actor.role() == UserRole.ADMIN) {
            return consultation;
        }
        boolean participant = (actor.role() == UserRole.PATIENT
                && consultation.getPatientId().equals(actor.userId()))
                || (actor.role() == UserRole.DOCTOR
                && consultation.getDoctorId().equals(actor.userId()));
        if (!participant) {
            // 404 而不是 403：与挂号单那边同理，403 会把「这个 id 存在」这件事说出去
            throw new BizException(ErrorCode.NOT_FOUND, "问诊不存在");
        }
        return consultation;
    }

    private void requireAssignedDoctor(Consultation consultation, CurrentUser actor) {
        if (!consultation.getDoctorId().equals(actor.userId())) {
            throw new BizException(ErrorCode.FORBIDDEN, "这不是您的问诊");
        }
    }

    private void requireRole(CurrentUser actor, UserRole expected) {
        if (actor == null || actor.role() != expected) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要 " + expected + " 角色");
        }
    }

    /** CAS 带 clearAutomatically，返回前重新读一次，避免把旧快照当结果交给调用方。 */
    private Consultation refresh(Long consultationId) {
        return consultationRepository.findById(consultationId).orElseThrow();
    }
}
