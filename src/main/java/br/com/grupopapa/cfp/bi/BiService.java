package br.com.grupopapa.cfp.bi;

import br.com.grupopapa.cfp.domain.Fornecedor;
import br.com.grupopapa.cfp.repository.ErpCompraRepository;
import br.com.grupopapa.cfp.repository.FornecedorRepository;
import br.com.grupopapa.cfp.security.UsuarioAutenticado;
import br.com.grupopapa.cfp.systock.SugestoesSystockResponse;
import br.com.grupopapa.cfp.systock.SystockService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Indicadores (B.I.) do portal, lidos direto das tabelas CFP_ (base do portal, nao o WinThor).
 *
 * Fornecedor: so os dados do CNPJ em uso. Admin: todos ou um fornecedor escolhido, com os
 * blocos extras de ranking, pendencias por fornecedor, analistas e acessos.
 * Cada bloco e lido separado: se um falhar, os outros continuam e o erro vai em "avisos".
 */
@Service
public class BiService {

    private static final Logger log = LoggerFactory.getLogger(BiService.class);

    private static final List<String> ABERTAS = List.of("RASCUNHO", "REVISAO");
    private static final List<String> EM_ANALISE = List.of("EM_ANALISE", "AGUARDANDO_DIRETORIA", "DIVERGENCIA");

    private final JdbcTemplate jdbc;
    private final SystockService systock;
    private final ErpVerbaRepository verbas;
    private final ErpCompraRepository erpCompra;
    private final FornecedorRepository fornecedorRepository;

    public BiService(DataSource dataSource, SystockService systock, ErpVerbaRepository verbas,
                     ErpCompraRepository erpCompra, FornecedorRepository fornecedorRepository) {
        // DataSource @Primary = base do portal (tabelas CFP_)
        this.jdbc = new JdbcTemplate(dataSource);
        this.systock = systock;
        this.verbas = verbas;
        this.erpCompra = erpCompra;
        this.fornecedorRepository = fornecedorRepository;
    }

    public Map<String, Object> indicadores(UsuarioAutenticado logado, int dias, Long fornecedorIdFiltro) {
        boolean admin = logado.isAdmin();
        Long forn = admin ? fornecedorIdFiltro : logado.getFornecedorId();
        if (!admin && forn == null) {
            throw new br.com.grupopapa.cfp.exception.NegocioException("Usuario sem fornecedor vinculado.");
        }
        boolean far = admin || (logado.getFornecedor() != null && logado.getFornecedor().isFarHabilitado());
        Timestamp inicio = Timestamp.valueOf(LocalDate.now().minusDays(dias).atStartOfDay());
        Filtro f = new Filtro(forn, inicio);
        List<String> avisos = new ArrayList<>();

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("dias", dias);
        r.put("inicio", inicio.toLocalDateTime().toLocalDate());
        r.put("fornecedorId", forn);
        r.put("visaoAdmin", admin);
        r.put("farHabilitado", far);
        r.put("cotacoes", bloco("cotacoes", avisos, () -> cotacoes(f)));
        r.put("systock", systockPendentes(logado, forn, avisos));
        // verbas: agora no painel proprio (/api/bi/verbas - VerbaPainelService, regra D - C da 1809)
        r.put("produtos", bloco("produtos", avisos, () -> produtos(f)));
        r.put("compras", bloco("pedidos de compra", avisos, () -> compras(f)));
        r.put("mensal", bloco("evolucao mensal", avisos, () -> mensal(f, far)));
        r.put("topProdutos", bloco("produtos mais comprados", avisos, () -> topProdutos(f)));
        r.put("precos", bloco("precos", avisos, () -> precos(f)));
        if (far) r.put("far", bloco("FAR", avisos, () -> far(f)));
        if (admin && forn == null) {
            r.put("rankingFornecedores", bloco("ranking de fornecedores", avisos, () -> rankingFornecedores(f)));
            r.put("pendenciasFornecedores", bloco("pendencias por fornecedor", avisos, () -> pendenciasFornecedores()));
            r.put("analistas", bloco("analistas", avisos, () -> analistas(f)));
            r.put("acessos", bloco("acessos", avisos, () -> acessos(f)));
        }
        r.put("movimentos", bloco("ultimas movimentacoes", avisos, () -> movimentos(f, far, admin)));
        r.put("avisos", avisos);
        return r;
    }

    // ------------------------------------------------------------------ blocos

    /**
     * Cotacao = pedido de compra ainda nao aprovado. Abertas: com o fornecedor (em digitacao ou devolvidas
     * para revisao). Em analise: enviadas, esperando a equipe/diretoria. Aprovada vira pedido.
     */
    private Map<String, Object> cotacoes(Filtro f) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("abertas", grupoCotacoes(f, ABERTAS));
        r.put("emAnalise", grupoCotacoes(f, EM_ANALISE));
        return r;
    }

    private Map<String, Object> grupoCotacoes(Filtro f, List<String> status) {
        String in = String.join(",", status.stream().map(s -> "'" + s + "'").toList());
        Map<String, Object> t = jdbc.queryForMap("SELECT COUNT(*) QTD, NVL(SUM(C.VALOR_TOTAL),0) VALOR,"
                + " COUNT(C.SYSTOCK_ID) SYSTOCK FROM CFP_PEDIDO_COMPRA C WHERE C.STATUS IN (" + in + ")"
                + f.forn("C"), f.params(false));
        List<Map<String, Object>> lista = new ArrayList<>();
        jdbc.query("SELECT * FROM (SELECT C.ID, C.NUMERO, C.STATUS, C.SYSTOCK_ID, C.VALOR_TOTAL,"
                        + " NVL(C.DT_ENVIO, NVL(C.DT_ATUALIZACAO, C.DT_CRIACAO)) DT, FO.RAZAO_SOCIAL,"
                        + " (SELECT COUNT(*) FROM CFP_PEDIDO_COMPRA_ITEM I WHERE I.PEDIDO_COMPRA_ID = C.ID) ITENS"
                        + " FROM CFP_PEDIDO_COMPRA C JOIN CFP_FORNECEDOR FO ON FO.ID = C.FORNECEDOR_ID"
                        + " WHERE C.STATUS IN (" + in + ")" + f.forn("C") + " ORDER BY DT DESC) WHERE ROWNUM <= 8",
                rs -> {
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("id", rs.getLong("ID"));
                    l.put("numero", rs.getString("NUMERO"));
                    l.put("status", rs.getString("STATUS"));
                    l.put("systockId", rs.getObject("SYSTOCK_ID") == null ? null : rs.getLong("SYSTOCK_ID"));
                    l.put("valor", rs.getBigDecimal("VALOR_TOTAL"));
                    l.put("itens", rs.getLong("ITENS"));
                    Timestamp dt = rs.getTimestamp("DT");
                    l.put("data", dt == null ? null : dt.toLocalDateTime());
                    l.put("fornecedor", rs.getString("RAZAO_SOCIAL"));
                    lista.add(l);
                }, f.params(false));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("quantidade", n(t.get("QTD")).longValue());
        r.put("valor", n(t.get("VALOR")));
        r.put("doSystock", n(t.get("SYSTOCK")).longValue());
        r.put("lista", lista);
        return r;
    }

    /** Sugestoes do Systock ainda nao trazidas para o portal (o fornecedor nao mexeu nelas). */
    private Map<String, Object> systockPendentes(UsuarioAutenticado logado, Long forn, List<String> avisos) {
        Map<String, Object> r = new LinkedHashMap<>();
        try {
            SugestoesSystockResponse resp = systock.listar(logado, logado.isAdmin() ? forn : null, false);
            r.put("habilitado", resp.habilitado());
            List<SugestoesSystockResponse.Sugestao> pend = resp.sugestoes().stream()
                    .filter(s -> s.importado() == null && !"FN".equals(s.statusCodigo()))
                    .toList();
            r.put("quantidade", (long) pend.size());
            r.put("valor", pend.stream().map(s -> s.valorTotal() == null ? BigDecimal.ZERO : s.valorTotal())
                    .reduce(BigDecimal.ZERO, BigDecimal::add));
            r.put("lista", pend.stream().limit(8).map(s -> {
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("idSystock", s.idPedido());
                l.put("status", s.statusRotulo());
                l.put("dataAbertura", s.dataAbertura());
                l.put("itens", s.qtdItens());
                l.put("valor", s.valorTotal());
                l.put("fornecedor", s.nomeFornecedor());
                return l;
            }).toList());
            if (resp.aviso() != null && resp.habilitado()) r.put("aviso", resp.aviso());
        } catch (RuntimeException e) {
            log.warn("B.I.: falha ao consultar o Systock: {}", e.getMessage());
            r.put("habilitado", false);
            r.put("quantidade", 0L);
            r.put("lista", List.of());
            avisos.add("Não foi possível consultar as sugestões do Systock agora.");
        }
        return r;
    }

    /** Totais de verba (mesmas regras do painel do fornecedor). */
    private static final class AcumVerba {
        BigDecimal aReceber = BigDecimal.ZERO, vencendo = BigDecimal.ZERO, mercadoria = BigDecimal.ZERO,
                vencida = BigDecimal.ZERO, lancada = BigDecimal.ZERO;
        int aApurar, comSaldo;

        void somar(ErpVerbaRepository.Verba v, LocalDate hoje, LocalDate em30, LocalDate desde) {
            if (v.emissao() != null && !v.emissao().isBefore(desde) && v.valor() != null) lancada = lancada.add(v.valor());
            boolean venceu = v.vencimento() != null && v.vencimento().isBefore(hoje);
            if (v.aApurar()) {
                if (!venceu) aApurar++;
                return;
            }
            BigDecimal saldo = v.saldo();
            if (saldo == null || saldo.compareTo(new BigDecimal("0.01")) < 0) return;
            comSaldo++;
            if (venceu) {
                vencida = vencida.add(saldo);
                return;
            }
            aReceber = aReceber.add(saldo);
            if (v.vencimento() != null && !v.vencimento().isAfter(em30)) vencendo = vencendo.add(saldo);
            if (mercadoria(v.formaPgto())) mercadoria = mercadoria.add(saldo);
        }

        Map<String, Object> mapa() {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("saldoAReceber", aReceber);
            r.put("vencendo30Dias", vencendo);
            r.put("emMercadoria", mercadoria);
            r.put("vencida", vencida);
            r.put("aApurar", aApurar);
            r.put("verbasComSaldo", comSaldo);
            r.put("lancadaPeriodo", lancada);
            return r;
        }
    }

    /** Admin, visao geral: verbas em aberto de todos os fornecedores ativos do portal (com os grupos). */
    private Map<String, Object> verbaGeral(Timestamp inicio, List<String> avisos) {
        try {
            Map<Long, Fornecedor> porCodigo = new LinkedHashMap<>();
            for (Fornecedor fo : fornecedorRepository.findAll()) {
                if (Boolean.TRUE.equals(fo.getAtivo()) && fo.getCodFornecedorErp() != null) {
                    porCodigo.putIfAbsent(fo.getCodFornecedorErp(), fo);
                }
            }
            if (porCodigo.isEmpty()) return null;
            // codigo -> principal do grupo; e principal -> fornecedor do portal (um por grupo, sem contar duas vezes)
            Map<Long, Long> grupo = verbas.grupos(porCodigo.keySet());
            Map<Long, Fornecedor> portalPorPrincipal = new LinkedHashMap<>();
            porCodigo.forEach((cod, fo) -> portalPorPrincipal.putIfAbsent(grupo.getOrDefault(cod, cod), fo));
            List<Long> todos = new ArrayList<>(grupo.keySet());
            porCodigo.keySet().forEach(c -> { if (!todos.contains(c)) todos.add(c); });

            ErpVerbaRepository.Resultado res = verbas.verbas(todos);
            LocalDate hoje = LocalDate.now(), em30 = hoje.plusDays(30), desde = inicio.toLocalDateTime().toLocalDate();
            AcumVerba total = new AcumVerba();
            Map<Long, AcumVerba> porFornecedor = new LinkedHashMap<>();
            for (ErpVerbaRepository.Verba v : res.verbas()) {
                Long princ = grupo.getOrDefault(v.codFornec(), v.codFornec());
                Fornecedor fo = portalPorPrincipal.get(princ);
                if (fo == null) continue;
                total.somar(v, hoje, em30, desde);
                porFornecedor.computeIfAbsent(fo.getId(), k -> new AcumVerba()).somar(v, hoje, em30, desde);
            }
            Map<Long, Fornecedor> porId = new HashMap<>();
            portalPorPrincipal.values().forEach(fo -> porId.put(fo.getId(), fo));
            List<Map<String, Object>> linhas = new ArrayList<>();
            porFornecedor.forEach((id, a) -> {
                if (a.comSaldo == 0 && a.aApurar == 0) return;
                Fornecedor fo = porId.get(id);
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("fornecedorId", id);
                l.put("fornecedor", fo.getRazaoSocial());
                l.put("codErp", fo.getCodFornecedorErp());
                l.putAll(a.mapa());
                linhas.add(l);
            });
            linhas.sort(Comparator.comparing((Map<String, Object> l) -> (BigDecimal) l.get("saldoAReceber")).reversed());
            Map<String, Object> r = total.mapa();
            r.put("fornecedores", linhas);
            r.put("aplicacoesLidas", res.aplicacoesLidas());
            if (res.aviso() != null) r.put("aviso", res.aviso());
            return r;
        } catch (DataAccessException e) {
            log.warn("B.I.: falha ao ler verbas de todos os fornecedores: {}", e.getMostSpecificCause().getMessage());
            avisos.add("Não foi possível consultar as verbas no WinThor.");
            return null;
        }
    }

    /** Verba do fornecedor (e do grupo dele) no WinThor. */
    private Map<String, Object> verba(Long fornecedorId, Timestamp inicio, List<String> avisos) {
        Map<String, Object> r = new LinkedHashMap<>();
        try {
            Fornecedor fo = fornecedorRepository.findById(fornecedorId).orElse(null);
            if (fo == null || fo.getCodFornecedorErp() == null) {
                r.put("aviso", "Fornecedor sem código no WinThor.");
                return r;
            }
            List<Long> grupo = new ArrayList<>(erpCompra.fornecedoresDoGrupo(fo.getCodFornecedorErp()).keySet());
            if (!grupo.contains(fo.getCodFornecedorErp())) grupo.add(fo.getCodFornecedorErp());
            ErpVerbaRepository.Resultado res = verbas.verbas(grupo);
            LocalDate hoje = LocalDate.now(), em30 = hoje.plusDays(30), desde = inicio.toLocalDateTime().toLocalDate();
            // saldoAReceber = saldo positivo de verbas NAO vencidas (vence hoje ainda conta).
            // vencendo30Dias e emMercadoria sao PARTES do saldoAReceber (nao somar com ele).
            // vencida fica FORA do saldoAReceber.
            BigDecimal aReceber = BigDecimal.ZERO, vencendo = BigDecimal.ZERO, emMercadoria = BigDecimal.ZERO,
                    vencida = BigDecimal.ZERO, lancadaPeriodo = BigDecimal.ZERO;
            int aApurar = 0;
            List<Map<String, Object>> lista = new ArrayList<>();
            for (ErpVerbaRepository.Verba v : res.verbas()) {
                if (v.emissao() != null && !v.emissao().isBefore(desde) && v.valor() != null) {
                    lancadaPeriodo = lancadaPeriodo.add(v.valor());
                }
                boolean venceu = v.vencimento() != null && v.vencimento().isBefore(hoje);
                boolean mercadoria = mercadoria(v.formaPgto());
                BigDecimal saldo = v.saldo();
                boolean comSaldo = saldo != null && saldo.compareTo(new BigDecimal("0.01")) >= 0;
                if (v.aApurar()) {
                    if (venceu) continue;
                    aApurar++;
                } else if (!comSaldo) {
                    continue;
                } else if (venceu) {
                    vencida = vencida.add(saldo);
                } else {
                    aReceber = aReceber.add(saldo);
                    if (v.vencimento() != null && !v.vencimento().isAfter(em30)) vencendo = vencendo.add(saldo);
                    if (mercadoria) emMercadoria = emMercadoria.add(saldo);
                }
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("numVerba", v.numVerba());
                l.put("codFornec", v.codFornec());
                l.put("emissao", v.emissao());
                l.put("vencimento", v.vencimento());
                l.put("valor", v.valor());
                l.put("aplicado", v.aplicado());
                l.put("saldo", v.aApurar() ? null : saldo);
                l.put("formaPgto", v.formaPgto());
                l.put("mercadoria", mercadoria);
                l.put("situacao", v.aApurar() ? "A_APURAR" : venceu ? "VENCIDA"
                        : (v.aplicado() != null && v.aplicado().signum() > 0) ? "PARCIAL" : "ABERTA");
                l.put("historico", v.historico());
                lista.add(l);
            }
            lista.sort(Comparator.comparing((Map<String, Object> l) -> (LocalDate) l.get("vencimento"),
                    Comparator.nullsLast(Comparator.naturalOrder())));
            r.put("saldoAReceber", aReceber);
            r.put("disponivel", aReceber);
            r.put("vencendo30Dias", vencendo);
            r.put("emMercadoria", emMercadoria);
            r.put("vencida", vencida);
            r.put("aApurar", aApurar);
            r.put("lancadaPeriodo", lancadaPeriodo);
            r.put("recebidaPeriodo", lancadaPeriodo);
            r.put("quantidadeComSaldo", lista.size());
            r.put("verbas", lista.size() > 20 ? lista.subList(0, 20) : lista);
            r.put("aplicacoesLidas", res.aplicacoesLidas());
            if (res.aviso() != null) r.put("aviso", res.aviso());
        } catch (DataAccessException e) {
            log.warn("B.I.: falha ao ler verbas no WinThor: {}", e.getMostSpecificCause().getMessage());
            avisos.add("Não foi possível consultar as verbas no WinThor.");
            return null;
        }
        return r;
    }

    private Map<String, Object> produtos(Filtro f) {
        Map<String, Object> r = new LinkedHashMap<>();
        Map<String, Long> status = new LinkedHashMap<>();
        for (String s : List.of("RASCUNHO", "ENVIADO", "APROVADO", "REPROVADO")) status.put(s, 0L);
        jdbc.query("SELECT STATUS, COUNT(*) QTD FROM CFP_PRODUTO P WHERE 1=1" + f.forn("P") + " GROUP BY STATUS",
                rs -> { status.put(rs.getString("STATUS"), rs.getLong("QTD")); }, f.params(false));
        r.put("porStatus", status);
        r.put("total", status.values().stream().mapToLong(Long::longValue).sum());

        Map<String, Object> per = jdbc.queryForMap("""
                SELECT SUM(CASE WHEN P.DT_ENVIO >= ? THEN 1 ELSE 0 END) ENVIADOS,
                       SUM(CASE WHEN P.STATUS = 'APROVADO' AND P.DT_ANALISE >= ? THEN 1 ELSE 0 END) APROVADOS,
                       SUM(CASE WHEN P.STATUS = 'REPROVADO' AND P.DT_ANALISE >= ? THEN 1 ELSE 0 END) REPROVADOS,
                       AVG(CASE WHEN P.DT_ANALISE >= ? AND P.DT_ENVIO IS NOT NULL
                                THEN CAST(P.DT_ANALISE AS DATE) - CAST(P.DT_ENVIO AS DATE) END) DIAS_ANALISE
                  FROM CFP_PRODUTO P WHERE 1=1""" + f.forn("P"),
                f.params(true, true, true, true));
        long aprov = n(per.get("APROVADOS")).longValue(), reprov = n(per.get("REPROVADOS")).longValue();
        r.put("enviadosPeriodo", n(per.get("ENVIADOS")).longValue());
        r.put("aprovadosPeriodo", aprov);
        r.put("reprovadosPeriodo", reprov);
        r.put("taxaAprovacao", aprov + reprov == 0 ? null : pct(aprov, aprov + reprov));
        r.put("diasMedioAnalise", dec(per.get("DIAS_ANALISE"), 1));
        return r;
    }

    private Map<String, Object> compras(Filtro f) {
        Map<String, Object> r = new LinkedHashMap<>();
        List<Map<String, Object>> status = new ArrayList<>();
        jdbc.query("SELECT STATUS, COUNT(*) QTD, NVL(SUM(VALOR_TOTAL),0) VALOR FROM CFP_PEDIDO_COMPRA C WHERE 1=1"
                        + f.forn("C") + " GROUP BY STATUS",
                rs -> { status.add(Map.of("status", rs.getString("STATUS"), "quantidade", rs.getLong("QTD"),
                        "valor", rs.getBigDecimal("VALOR"))); }, f.params(false));
        r.put("porStatus", status);

        Map<String, Object> per = jdbc.queryForMap("""
                SELECT SUM(CASE WHEN C.DT_CRIACAO >= ? THEN 1 ELSE 0 END) CRIADOS,
                       SUM(CASE WHEN C.DT_CRIACAO >= ? AND C.SYSTOCK_ID IS NOT NULL THEN 1 ELSE 0 END) DO_SYSTOCK,
                       SUM(CASE WHEN C.STATUS = 'APROVADO' AND C.DT_ANALISE >= ? THEN 1 ELSE 0 END) APROVADOS,
                       NVL(SUM(CASE WHEN C.STATUS = 'APROVADO' AND C.DT_ANALISE >= ? THEN C.VALOR_TOTAL END),0) VALOR_APROVADO,
                       SUM(CASE WHEN C.STATUS = 'REPROVADO' AND C.DT_ANALISE >= ? THEN 1 ELSE 0 END) REPROVADOS,
                       SUM(CASE WHEN C.STATUS_INTEGRACAO = 'GERADA' AND C.DT_INTEGRACAO >= ? THEN 1 ELSE 0 END) INTEGRADOS,
                       AVG(CASE WHEN C.DT_ANALISE >= ? AND C.DT_ENVIO IS NOT NULL
                                THEN CAST(C.DT_ANALISE AS DATE) - CAST(C.DT_ENVIO AS DATE) END) DIAS_ANALISE,
                       SUM(CASE WHEN C.STATUS IN ('EM_ANALISE','AGUARDANDO_DIRETORIA','DIVERGENCIA') THEN 1 ELSE 0 END) EM_ANALISE,
                       NVL(SUM(CASE WHEN C.STATUS IN ('EM_ANALISE','AGUARDANDO_DIRETORIA','DIVERGENCIA') THEN C.VALOR_TOTAL END),0) VALOR_EM_ANALISE
                  FROM CFP_PEDIDO_COMPRA C WHERE 1=1""" + f.forn("C"),
                f.params(true, true, true, true, true, true, true));
        long criados = n(per.get("CRIADOS")).longValue(), aprov = n(per.get("APROVADOS")).longValue();
        BigDecimal valorAprov = n(per.get("VALOR_APROVADO"));
        r.put("criadosPeriodo", criados);
        r.put("doSystockPeriodo", n(per.get("DO_SYSTOCK")).longValue());
        r.put("aprovadosPeriodo", aprov);
        r.put("reprovadosPeriodo", n(per.get("REPROVADOS")).longValue());
        r.put("valorAprovadoPeriodo", valorAprov);
        r.put("ticketMedio", aprov == 0 ? null : valorAprov.divide(BigDecimal.valueOf(aprov), 2, RoundingMode.HALF_UP));
        r.put("integradosPeriodo", n(per.get("INTEGRADOS")).longValue());
        r.put("diasMedioAnalise", dec(per.get("DIAS_ANALISE"), 1));
        r.put("emAnalise", n(per.get("EM_ANALISE")).longValue());
        r.put("valorEmAnalise", n(per.get("VALOR_EM_ANALISE")));
        return r;
    }

    /** Ultimos 12 meses (inclui o atual), sem depender do periodo escolhido. */
    private List<Map<String, Object>> mensal(Filtro f, boolean far) {
        YearMonth atual = YearMonth.now();
        Map<String, Map<String, Object>> meses = new LinkedHashMap<>();
        for (int i = 11; i >= 0; i--) {
            YearMonth m = atual.minusMonths(i);
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("mes", m.toString());
            l.put("comprasEnviadas", 0L);
            l.put("valorAprovado", BigDecimal.ZERO);
            l.put("produtosEnviados", 0L);
            l.put("produtosAprovados", 0L);
            if (far) l.put("far", 0L);
            meses.put(m.toString(), l);
        }
        Timestamp desde = Timestamp.valueOf(atual.minusMonths(11).atDay(1).atStartOfDay());
        Filtro g = new Filtro(f.fornecedorId(), desde);
        jdbc.query("SELECT TO_CHAR(C.DT_ENVIO,'YYYY-MM') MES, COUNT(*) QTD FROM CFP_PEDIDO_COMPRA C WHERE C.DT_ENVIO >= ?"
                        + g.forn("C") + " GROUP BY TO_CHAR(C.DT_ENVIO,'YYYY-MM')",
                rs -> { put(meses, rs.getString("MES"), "comprasEnviadas", rs.getLong("QTD")); }, g.params(true));
        jdbc.query("SELECT TO_CHAR(C.DT_ANALISE,'YYYY-MM') MES, NVL(SUM(C.VALOR_TOTAL),0) V FROM CFP_PEDIDO_COMPRA C"
                        + " WHERE C.STATUS = 'APROVADO' AND C.DT_ANALISE >= ?" + g.forn("C")
                        + " GROUP BY TO_CHAR(C.DT_ANALISE,'YYYY-MM')",
                rs -> { put(meses, rs.getString("MES"), "valorAprovado", rs.getBigDecimal("V")); }, g.params(true));
        jdbc.query("SELECT TO_CHAR(P.DT_ENVIO,'YYYY-MM') MES, COUNT(*) QTD FROM CFP_PRODUTO P WHERE P.DT_ENVIO >= ?"
                        + g.forn("P") + " GROUP BY TO_CHAR(P.DT_ENVIO,'YYYY-MM')",
                rs -> { put(meses, rs.getString("MES"), "produtosEnviados", rs.getLong("QTD")); }, g.params(true));
        jdbc.query("SELECT TO_CHAR(P.DT_ANALISE,'YYYY-MM') MES, COUNT(*) QTD FROM CFP_PRODUTO P"
                        + " WHERE P.STATUS = 'APROVADO' AND P.DT_ANALISE >= ?" + g.forn("P")
                        + " GROUP BY TO_CHAR(P.DT_ANALISE,'YYYY-MM')",
                rs -> { put(meses, rs.getString("MES"), "produtosAprovados", rs.getLong("QTD")); }, g.params(true));
        if (far) {
            jdbc.query("SELECT TO_CHAR(F.DT_CRIACAO,'YYYY-MM') MES, COUNT(*) QTD FROM CFP_FAR F WHERE F.DT_CRIACAO >= ?"
                            + g.forn("F") + " GROUP BY TO_CHAR(F.DT_CRIACAO,'YYYY-MM')",
                    rs -> { put(meses, rs.getString("MES"), "far", rs.getLong("QTD")); }, g.params(true));
        }
        return new ArrayList<>(meses.values());
    }

    private List<Map<String, Object>> topProdutos(Filtro f) {
        List<Map<String, Object>> r = new ArrayList<>();
        jdbc.query("""
                SELECT * FROM (
                  SELECT I.CODPROD_ERP, MAX(I.DESCRICAO) DESCRICAO, MAX(I.UNIDADE) UNIDADE,
                         SUM(I.QUANTIDADE) QTD, SUM(I.QUANTIDADE * I.PRECO_UNITARIO) VALOR, COUNT(DISTINCT C.ID) PEDIDOS
                    FROM CFP_PEDIDO_COMPRA_ITEM I JOIN CFP_PEDIDO_COMPRA C ON C.ID = I.PEDIDO_COMPRA_ID
                   WHERE C.STATUS = 'APROVADO' AND C.DT_ANALISE >= ?""" + f.forn("C") + """
                   GROUP BY I.CODPROD_ERP
                   ORDER BY VALOR DESC NULLS LAST
                ) WHERE ROWNUM <= 10""",
                rs -> {
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("codProd", rs.getObject("CODPROD_ERP"));
                    l.put("descricao", rs.getString("DESCRICAO"));
                    l.put("unidade", rs.getString("UNIDADE"));
                    l.put("quantidade", rs.getBigDecimal("QTD"));
                    l.put("valor", rs.getBigDecimal("VALOR"));
                    l.put("pedidos", rs.getLong("PEDIDOS"));
                    r.add(l);
                }, f.params(true));
        return r;
    }

    /** Preco pedido x ultimo preco de entrada (gravado no item) e aderencia a sugestao do Systock. */
    private Map<String, Object> precos(Filtro f) {
        Map<String, Object> m = jdbc.queryForMap("""
                SELECT COUNT(CASE WHEN I.ULTIMO_PRECO > 0 AND I.PRECO_UNITARIO > 0 THEN 1 END) COMPARADOS,
                       AVG(CASE WHEN I.ULTIMO_PRECO > 0 AND I.PRECO_UNITARIO > 0
                                THEN (I.PRECO_UNITARIO - I.ULTIMO_PRECO) / I.ULTIMO_PRECO * 100 END) VARIACAO_MEDIA,
                       COUNT(CASE WHEN I.ULTIMO_PRECO > 0 AND I.PRECO_UNITARIO > I.ULTIMO_PRECO * 1.0001 THEN 1 END) ACIMA,
                       COUNT(CASE WHEN I.ULTIMO_PRECO > 0 AND I.PRECO_UNITARIO > 0 AND I.PRECO_UNITARIO < I.ULTIMO_PRECO * 0.9999 THEN 1 END) ABAIXO,
                       NVL(SUM(CASE WHEN I.QTDE_SYSTOCK > 0 THEN I.QTDE_SYSTOCK END),0) QTD_SYSTOCK,
                       NVL(SUM(CASE WHEN I.QTDE_SYSTOCK > 0 THEN I.QUANTIDADE END),0) QTD_PEDIDA_SYSTOCK
                  FROM CFP_PEDIDO_COMPRA_ITEM I JOIN CFP_PEDIDO_COMPRA C ON C.ID = I.PEDIDO_COMPRA_ID
                 WHERE C.DT_CRIACAO >= ? AND C.STATUS NOT IN ('CANCELADO','RASCUNHO')""" + f.forn("C"),
                f.params(true));
        Map<String, Object> r = new LinkedHashMap<>();
        long comparados = n(m.get("COMPARADOS")).longValue();
        r.put("itensComparados", comparados);
        r.put("variacaoMedia", dec(m.get("VARIACAO_MEDIA"), 2));
        r.put("itensAcima", n(m.get("ACIMA")).longValue());
        r.put("itensAbaixo", n(m.get("ABAIXO")).longValue());
        r.put("itensIguais", Math.max(0, comparados - n(m.get("ACIMA")).longValue() - n(m.get("ABAIXO")).longValue()));
        BigDecimal sug = n(m.get("QTD_SYSTOCK")), ped = n(m.get("QTD_PEDIDA_SYSTOCK"));
        r.put("qtdSugeridaSystock", sug);
        r.put("qtdPedidaSystock", ped);
        r.put("aderenciaSystock", sug.signum() == 0 ? null
                : ped.multiply(BigDecimal.valueOf(100)).divide(sug, 1, RoundingMode.HALF_UP));
        return r;
    }

    private Map<String, Object> far(Filtro f) {
        Map<String, Object> r = new LinkedHashMap<>();
        Map<String, Long> status = new LinkedHashMap<>();
        for (String s : List.of("EM_ANALISE", "PENDENTE_INFORMACOES", "AGUARDANDO_DESCARTE",
                "FINALIZADO_APROVADO", "FINALIZADO_REPROVADO")) status.put(s, 0L);
        jdbc.query("SELECT STATUS, COUNT(*) QTD FROM CFP_FAR F WHERE 1=1" + f.forn("F") + " GROUP BY STATUS",
                rs -> { status.merge(rs.getString("STATUS"), rs.getLong("QTD"), Long::sum); }, f.params(false));
        r.put("porStatus", status);
        r.put("abertas", status.getOrDefault("EM_ANALISE", 0L) + status.getOrDefault("PENDENTE_INFORMACOES", 0L)
                + status.getOrDefault("AGUARDANDO_DESCARTE", 0L));
        Map<String, Object> per = jdbc.queryForMap("""
                SELECT COUNT(*) REGISTRADAS,
                       SUM(CASE WHEN F.STATUS LIKE 'FINALIZADO%' THEN 1 ELSE 0 END) FINALIZADAS,
                       SUM(CASE WHEN F.BAIXA_FISCAL_TIPO IS NOT NULL THEN 1 ELSE 0 END) COM_BAIXA,
                       NVL(SUM(F.QTD_PRODUTOS),0) QTD
                  FROM CFP_FAR F WHERE F.DT_CRIACAO >= ?""" + f.forn("F"), f.params(true));
        r.put("registradasPeriodo", n(per.get("REGISTRADAS")).longValue());
        r.put("finalizadasPeriodo", n(per.get("FINALIZADAS")).longValue());
        r.put("comBaixaPeriodo", n(per.get("COM_BAIXA")).longValue());
        r.put("quantidadePeriodo", n(per.get("QTD")));
        List<Map<String, Object>> motivos = new ArrayList<>();
        jdbc.query("""
                SELECT * FROM (
                  SELECT NVL(M.DESCRICAO, 'Sem motivo') MOTIVO, COUNT(DISTINCT F.ID) FARS, NVL(SUM(I.QUANTIDADE),0) QTD
                    FROM CFP_FAR F JOIN CFP_FAR_ITEM I ON I.FAR_ID = F.ID
                    LEFT JOIN CFP_FAR_MOTIVO M ON M.ID = I.MOTIVO_ID
                   WHERE F.DT_CRIACAO >= ?""" + f.forn("F") + """
                   GROUP BY NVL(M.DESCRICAO, 'Sem motivo')
                   ORDER BY FARS DESC, QTD DESC
                ) WHERE ROWNUM <= 8""",
                rs -> { motivos.add(Map.of("motivo", rs.getString("MOTIVO"), "fars", rs.getLong("FARS"),
                        "quantidade", rs.getBigDecimal("QTD"))); }, f.params(true));
        r.put("motivos", motivos);
        return r;
    }

    private List<Map<String, Object>> rankingFornecedores(Filtro f) {
        List<Map<String, Object>> r = new ArrayList<>();
        jdbc.query("""
                SELECT * FROM (
                  SELECT FO.ID, FO.RAZAO_SOCIAL, FO.COD_FORNEC_ERP,
                         COUNT(*) PEDIDOS, NVL(SUM(C.VALOR_TOTAL),0) VALOR
                    FROM CFP_PEDIDO_COMPRA C JOIN CFP_FORNECEDOR FO ON FO.ID = C.FORNECEDOR_ID
                   WHERE C.STATUS = 'APROVADO' AND C.DT_ANALISE >= ?
                   GROUP BY FO.ID, FO.RAZAO_SOCIAL, FO.COD_FORNEC_ERP
                   ORDER BY VALOR DESC
                ) WHERE ROWNUM <= 10""",
                rs -> {
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("fornecedorId", rs.getLong("ID"));
                    l.put("fornecedor", rs.getString("RAZAO_SOCIAL"));
                    l.put("codErp", rs.getObject("COD_FORNEC_ERP"));
                    l.put("pedidos", rs.getLong("PEDIDOS"));
                    l.put("valor", rs.getBigDecimal("VALOR"));
                    r.add(l);
                }, f.inicio());
        return r;
    }

    /** O que esta parado esperando a equipe, por fornecedor (nao depende do periodo). */
    private List<Map<String, Object>> pendenciasFornecedores() {
        List<Map<String, Object>> r = new ArrayList<>();
        jdbc.query("""
                SELECT * FROM (
                  SELECT FO.ID, FO.RAZAO_SOCIAL, FO.COD_FORNEC_ERP,
                         (SELECT COUNT(*) FROM CFP_PRODUTO P WHERE P.FORNECEDOR_ID = FO.ID AND P.STATUS = 'ENVIADO') PRODUTOS,
                         (SELECT COUNT(*) FROM CFP_PEDIDO_COMPRA C WHERE C.FORNECEDOR_ID = FO.ID
                             AND C.STATUS IN ('EM_ANALISE','AGUARDANDO_DIRETORIA','DIVERGENCIA')) COMPRAS,
                         (SELECT COUNT(*) FROM CFP_FAR F WHERE F.FORNECEDOR_ID = FO.ID AND F.STATUS = 'EM_ANALISE') FARS
                    FROM CFP_FORNECEDOR FO
                ) WHERE PRODUTOS + COMPRAS + FARS > 0
                  ORDER BY PRODUTOS + COMPRAS + FARS DESC""",
                rs -> {
                    if (r.size() >= 10) return;
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("fornecedorId", rs.getLong("ID"));
                    l.put("fornecedor", rs.getString("RAZAO_SOCIAL"));
                    l.put("codErp", rs.getObject("COD_FORNEC_ERP"));
                    l.put("produtos", rs.getLong("PRODUTOS"));
                    l.put("compras", rs.getLong("COMPRAS"));
                    l.put("fars", rs.getLong("FARS"));
                    r.add(l);
                });
        return r;
    }

    /** Quantas analises cada pessoa da equipe fez no periodo. */
    private List<Map<String, Object>> analistas(Filtro f) {
        List<Map<String, Object>> r = new ArrayList<>();
        jdbc.query("""
                SELECT U.NOME,
                       SUM(CASE WHEN X.TIPO = 'P' THEN 1 ELSE 0 END) PRODUTOS,
                       SUM(CASE WHEN X.TIPO = 'C' THEN 1 ELSE 0 END) COMPRAS
                  FROM (SELECT 'P' TIPO, USUARIO_ANALISE_ID UID_ FROM CFP_PRODUTO WHERE DT_ANALISE >= ? AND USUARIO_ANALISE_ID IS NOT NULL
                        UNION ALL
                        SELECT 'C', USUARIO_ANALISE_ID FROM CFP_PEDIDO_COMPRA WHERE DT_ANALISE >= ? AND USUARIO_ANALISE_ID IS NOT NULL) X
                  JOIN CFP_USUARIO U ON U.ID = X.UID_
                 GROUP BY U.NOME
                 ORDER BY COUNT(*) DESC""",
                rs -> { r.add(Map.of("nome", rs.getString("NOME"), "produtos", rs.getLong("PRODUTOS"),
                        "compras", rs.getLong("COMPRAS"))); }, f.inicio(), f.inicio());
        return r;
    }

    private Map<String, Object> acessos(Filtro f) {
        Map<String, Object> m = jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM CFP_FORNECEDOR WHERE ATIVO = 1) FORNECEDORES_ATIVOS,
                       (SELECT COUNT(*) FROM CFP_FORNECEDOR FO WHERE FO.ATIVO = 1
                           AND NOT EXISTS (SELECT 1 FROM CFP_USUARIO U WHERE U.FORNECEDOR_ID = FO.ID AND U.ATIVO = 1)) SEM_USUARIO,
                       (SELECT COUNT(*) FROM CFP_USUARIO WHERE ATIVO = 1 AND PERFIL = 'FORNECEDOR') USUARIOS,
                       (SELECT COUNT(*) FROM CFP_USUARIO WHERE ATIVO = 1 AND PERFIL = 'FORNECEDOR' AND DT_ULTIMO_ACESSO >= ?) ACESSARAM
                  FROM DUAL""", f.inicio());
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("fornecedoresAtivos", n(m.get("FORNECEDORES_ATIVOS")).longValue());
        r.put("fornecedoresSemUsuario", n(m.get("SEM_USUARIO")).longValue());
        r.put("usuariosFornecedor", n(m.get("USUARIOS")).longValue());
        r.put("usuariosQueAcessaram", n(m.get("ACESSARAM")).longValue());
        return r;
    }

    private List<Map<String, Object>> movimentos(Filtro f, boolean far, boolean admin) {
        String fc = f.fornecedorId() == null ? "" : " AND C.FORNECEDOR_ID = ?";
        String ff = f.fornecedorId() == null ? "" : " AND F.FORNECEDOR_ID = ?";
        String sql = """
                SELECT 'COMPRA' TIPO, C.ID REF_ID, C.NUMERO, H.EVENTO, H.DESCRICAO, H.DT_EVENTO, FO.RAZAO_SOCIAL
                  FROM CFP_PEDIDO_COMPRA_HIST H JOIN CFP_PEDIDO_COMPRA C ON C.ID = H.PEDIDO_COMPRA_ID
                  JOIN CFP_FORNECEDOR FO ON FO.ID = C.FORNECEDOR_ID
                 WHERE H.DT_EVENTO >= SYSDATE - 60""" + fc;
        List<Object> p = new ArrayList<>();
        if (f.fornecedorId() != null) p.add(f.fornecedorId());
        if (far) {
            sql += """

                    UNION ALL
                    SELECT 'FAR', F.ID, F.NUMERO_FAR, H.EVENTO, H.DESCRICAO, H.DT_EVENTO, FO.RAZAO_SOCIAL
                      FROM CFP_FAR_HIST H JOIN CFP_FAR F ON F.ID = H.FAR_ID
                      JOIN CFP_FORNECEDOR FO ON FO.ID = F.FORNECEDOR_ID
                     WHERE H.DT_EVENTO >= SYSDATE - 60""" + ff;
            if (f.fornecedorId() != null) p.add(f.fornecedorId());
        }
        List<Map<String, Object>> r = new ArrayList<>();
        jdbc.query("SELECT * FROM (" + sql + " ORDER BY DT_EVENTO DESC) WHERE ROWNUM <= 12",
                rs -> {
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("tipo", rs.getString("TIPO"));
                    l.put("id", rs.getLong("REF_ID"));
                    l.put("numero", rs.getString("NUMERO"));
                    l.put("evento", rs.getString("EVENTO"));
                    l.put("descricao", rs.getString("DESCRICAO"));
                    Timestamp t = rs.getTimestamp("DT_EVENTO");
                    l.put("data", t == null ? null : t.toLocalDateTime());
                    if (admin) l.put("fornecedor", rs.getString("RAZAO_SOCIAL"));
                    r.add(l);
                }, p.toArray());
        return r;
    }

    // ----------------------------------------------------------------- apoio

    /** Verba paga em mercadoria (bonificacao). Na PCVERBA pode vir 'M' ou 'MERC' (a 1809 mostra "MERC."). */
    static boolean mercadoria(String formaPgto) {
        if (formaPgto == null) return false;
        String f = formaPgto.trim().toUpperCase().replace(".", "");
        return f.equals("M") || f.startsWith("MERC");
    }

    /** Filtro por fornecedor (null = todos) e data inicial do periodo. */
    private record Filtro(Long fornecedorId, Timestamp inicio) {
        String forn(String alias) {
            return fornecedorId == null ? "" : " AND " + alias + ".FORNECEDOR_ID = ?";
        }

        /** Parametros na ordem do SQL: uma data por "true" e depois o fornecedor (se houver). */
        Object[] params(boolean... datas) {
            List<Object> p = new ArrayList<>();
            for (boolean d : datas) if (d) p.add(inicio);
            if (fornecedorId != null) p.add(fornecedorId);
            return p.toArray();
        }
    }

    private <T> Object bloco(String nome, List<String> avisos, Supplier<T> s) {
        try {
            return s.get();
        } catch (DataAccessException e) {
            log.warn("B.I.: falha ao calcular {}: {}", nome, e.getMostSpecificCause().getMessage());
            avisos.add("Não foi possível calcular: " + nome + ".");
            return null;
        }
    }

    private static void put(Map<String, Map<String, Object>> meses, String mes, String campo, Object valor) {
        Map<String, Object> l = meses.get(mes);
        if (l != null && valor != null) l.put(campo, valor);
    }

    private static BigDecimal n(Object o) {
        if (o == null) return BigDecimal.ZERO;
        if (o instanceof BigDecimal b) return b;
        if (o instanceof Number x) return new BigDecimal(x.toString());
        return BigDecimal.ZERO;
    }

    private static BigDecimal dec(Object o, int casas) {
        return o == null ? null : n(o).setScale(casas, RoundingMode.HALF_UP);
    }

    private static BigDecimal pct(long a, long total) {
        return BigDecimal.valueOf(a * 100.0 / total).setScale(1, RoundingMode.HALF_UP);
    }
}
