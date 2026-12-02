package ar.edu.utn.cajasliterarias.backend.service;

import ar.edu.utn.cajasliterarias.backend.dto.CrearPagoRequest;
import ar.edu.utn.cajasliterarias.backend.enums.EstadoEdicion;
import ar.edu.utn.cajasliterarias.backend.enums.EstadoPago;
import ar.edu.utn.cajasliterarias.backend.enums.EstadoSuscripcion;
import ar.edu.utn.cajasliterarias.backend.model.Administradora;
import ar.edu.utn.cajasliterarias.backend.model.Edicion;
import ar.edu.utn.cajasliterarias.backend.model.Pago;
import ar.edu.utn.cajasliterarias.backend.model.Suscripcion;
import ar.edu.utn.cajasliterarias.backend.repository.AdministradoraRepository;
import ar.edu.utn.cajasliterarias.backend.repository.EdicionRepository;
import ar.edu.utn.cajasliterarias.backend.repository.PagoRepository;
import ar.edu.utn.cajasliterarias.backend.repository.SuscripcionRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Service
public class PagoService {

    private static final DateTimeFormatter FORMATO_FECHA = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final PagoRepository pagoRepository;
    private final SuscripcionRepository suscripcionRepository;
    private final EdicionRepository edicionRepository;
    private final AdministradoraRepository administradoraRepository;
    private final Clock clock;

    public PagoService(
            PagoRepository pagoRepository,
            SuscripcionRepository suscripcionRepository,
            EdicionRepository edicionRepository,
            AdministradoraRepository administradoraRepository,
            Clock clock
    ) {
        this.pagoRepository = pagoRepository;
        this.suscripcionRepository = suscripcionRepository;
        this.edicionRepository = edicionRepository;
        this.administradoraRepository = administradoraRepository;
        this.clock = clock;
    }

    /**
     * Registra un pago nuevo, en estado PENDIENTE hasta que alguien lo valide.
     * Reglas (P0):
     * - el monto es obligatorio y mayor a cero;
     * - la edición debe estar ABIERTA y la suscripción ACTIVA;
     * - solo antes de la fecha de corte: desde ese día (inclusive) ya no se registran pagos;
     * - como máximo un pago por suscripción y edición (chequeo previo + UNIQUE en la base).
     * La edición se lee con bloqueo (la misma fila que bloquea el corte), así esta operación
     * y el cierre no se pisan.
     * Datos mal formados -> IllegalArgumentException (400).
     * Conflictos de estado (edición cerrada o pasada la fecha de corte, suscripción no activa,
     * pago duplicado) -> IllegalStateException (409).
     */
    @Transactional
    public Pago registrarPago(CrearPagoRequest request) {
        if (request == null || request.getSuscripcionId() == null || request.getEdicionId() == null) {
            throw new IllegalArgumentException("Se requieren suscripcionId y edicionId.");
        }
        BigDecimal monto = request.getMonto();
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("El monto del pago es obligatorio y debe ser mayor a cero.");
        }

        Suscripcion suscripcion = suscripcionRepository.findById(request.getSuscripcionId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "No existe la suscripción con id " + request.getSuscripcionId()
                ));

        Edicion edicion = edicionRepository.findByIdForUpdate(request.getEdicionId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "No existe la edición con id " + request.getEdicionId()
                ));

        if (edicion.getEstado() != EstadoEdicion.ABIERTA) {
            throw new IllegalStateException(
                    "No se pueden registrar pagos para la edición " + edicion.getId() + ": no está abierta."
            );
        }

        verificarAntesDelCorte(edicion, "No se pueden registrar pagos para la edición " + edicion.getId());

        if (suscripcion.getEstado() != EstadoSuscripcion.ACTIVA) {
            throw new IllegalStateException(
                    "No se puede registrar un pago para una suscripción en estado " + suscripcion.getEstado() + "."
            );
        }

        if (pagoRepository.existsBySuscripcionIdAndEdicionId(suscripcion.getId(), edicion.getId())) {
            throw pagoDuplicado();
        }

        Pago pago = new Pago();
        pago.setSuscripcion(suscripcion);
        pago.setEdicion(edicion);
        pago.setMonto(monto);
        pago.setFechaPago(LocalDate.now(clock));
        pago.setEstado(EstadoPago.PENDIENTE);

        try {
            // saveAndFlush: si dos solicitudes pasaron el chequeo previo a la vez,
            // el UNIQUE de la base rechaza a la segunda y lo traducimos a un error controlado.
            return pagoRepository.saveAndFlush(pago);
        } catch (DataIntegrityViolationException e) {
            throw pagoDuplicado();
        }
    }

    /**
     * Lista los pagos pendientes de validar (para el panel de conciliación).
     */
    public List<Pago> listarPendientes() {
        return pagoRepository.findByEstado(EstadoPago.PENDIENTE);
    }

    /**
     * Historial de pagos validados (del más reciente al más viejo), con quién y cuándo los validó.
     */
    public List<Pago> listarValidados() {
        return pagoRepository.findByEstadoOrderByFechaValidacionDesc(EstadoPago.VALIDADO);
    }

    /**
     * Marca un pago como validado, registrando fecha, hora y la administradora que lo validó.
     * Un pago se valida una sola vez: la fecha/hora de validación define la prioridad por cupo
     * en el corte, así que no puede pisarse. Solo se valida antes de la fecha de corte y con
     * la edición ABIERTA.
     * Orden de bloqueo (el mismo que usa el corte): primero la edición, después el pago.
     * Se bloquea la edición antes de leer el pago para que Hibernate la traiga fresca de la base
     * (si leyéramos el pago primero, la edición ya quedaría en memoria y el bloqueo no la refrescaría).
     */
    @Transactional
    public Pago validarPago(Long pagoId, String emailAdmin) {
        Long edicionId = pagoRepository.findEdicionIdByPagoId(pagoId)
                .orElseThrow(() -> pagoInexistente(pagoId));

        Edicion edicion = edicionRepository.findByIdForUpdate(edicionId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "No existe la edición con id " + edicionId
                ));

        Pago pago = pagoRepository.findByIdForUpdate(pagoId)
                .orElseThrow(() -> pagoInexistente(pagoId));

        if (pago.getEstado() == EstadoPago.VALIDADO) {
            throw new IllegalStateException(
                    "El pago " + pagoId + " ya fue validado el " + pago.getFechaValidacion() + "."
            );
        }

        if (edicion.getEstado() != EstadoEdicion.ABIERTA) {
            throw new IllegalStateException(
                    "No se puede validar el pago " + pagoId + ": la edición " + edicion.getId()
                            + " no está abierta."
            );
        }

        verificarAntesDelCorte(edicion, "No se puede validar el pago " + pagoId);

        Administradora admin = administradoraRepository.findByEmail(emailAdmin)
                .orElseThrow(() -> new IllegalStateException(
                        "No se encontró la administradora de la sesión."
                ));

        pago.setEstado(EstadoPago.VALIDADO);
        pago.setFechaValidacion(LocalDateTime.now(clock));
        pago.setValidadoPor(admin);

        return pagoRepository.save(pago);
    }

    /**
     * Frontera temporal del corte: los pagos se registran y validan solo ANTES de la fecha de corte.
     * Desde ese día (inclusive) la edición queda lista para cerrarse y los pagos ya no cambian.
     */
    private void verificarAntesDelCorte(Edicion edicion, String accion) {
        LocalDate hoy = LocalDate.now(clock);
        if (!hoy.isBefore(edicion.getFechaCorte())) {
            throw new IllegalStateException(
                    accion + ": la fecha de corte fue el "
                            + edicion.getFechaCorte().format(FORMATO_FECHA) + "."
            );
        }
    }

    private IllegalArgumentException pagoInexistente(Long pagoId) {
        return new IllegalArgumentException("No existe el pago con id " + pagoId);
    }

    private IllegalStateException pagoDuplicado() {
        return new IllegalStateException(
                "Ya existe un pago registrado para esta suscripción en esta edición."
        );
    }

}