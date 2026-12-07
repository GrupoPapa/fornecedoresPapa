package br.com.grupopapa.cfp.impressao;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Estoque do WinThor para a analise da sugestao de compra (impressao).
 *
 * Por produto, somando as filiais informadas (PCEST):
 *  - disponivel = QTESTGER - QTRESERV - QTBLOQUEADA - QTPENDENTE (mesma conta do "disponivel" do WinThor)
 *  - pedidos pendentes = QTPEDIDA (compras ja pedidas ao fornecedor e ainda nao recebidas)
 * Lido com SELECT * para tolerar colunas que nao existam na versao da base.
 */
@Repository
public class ErpEstoqueAnaliseRepository {

    private static final Logger log = LoggerFactory.getLogger(ErpEstoqueAnaliseRepository.class);

    private final JdbcTemplate jdbc;

    public ErpEstoqueAnaliseRepository(@Qualifier("erpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Estoque(String unidade, BigDecimal disponivel, BigDecimal pedidosPendentes) { }

    public Map<Long, Estoque> estoque(Collection<Long> codigos, Collection<String> filiais) {
        List<Long> cods = codigos.stream().filter(c -> c != null).distinct().limit(900).toList();
        Map<Long, Estoque> r = new HashMap<>();
        if (cods.isEmpty()) return r;
        String marcCod = cods.stream().map(c -> "?").collect(Collectors.joining(","));

        Map<Long, String> unidades = new HashMap<>();
        try {
            jdbc.query("SELECT CODPROD, UNIDADE FROM PCPRODUT WHERE CODPROD IN (" + marcCod + ")",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                            unidades.put(rs.getLong("CODPROD"), rs.getString("UNIDADE")), cods.toArray());
        } catch (DataAccessException e) {
            log.warn("Analise da sugestao: falha ao ler unidades: {}", e.getMostSpecificCause().getMessage());
        }

        Map<Long, BigDecimal> disponivel = new HashMap<>();
        Map<Long, BigDecimal> pendente = new HashMap<>();
        List<Object> params = new ArrayList<>(cods);
        String filtroFilial = "";
        List<String> fil = filiais == null ? List.of() : filiais.stream().filter(f -> f != null && !f.isBlank()).toList();
        if (!fil.isEmpty()) {
            filtroFilial = " AND CODFILIAL IN (" + fil.stream().map(f -> "?").collect(Collectors.joining(",")) + ")";
            params.addAll(fil);
        }
        try {
            for (Map<String, Object> m : jdbc.queryForList("SELECT * FROM PCEST WHERE CODPROD IN (" + marcCod + ")"
                    + filtroFilial, params.toArray())) {
                ErpPedidoImpressaoRepository.Linha l = new ErpPedidoImpressaoRepository.Linha(m);
                Long cod = l.l("CODPROD");
                BigDecimal disp = zero(l.n("QTESTGER"))
                        .subtract(zero(l.n("QTRESERV")))
                        .subtract(zero(l.n("QTBLOQUEADA")))
                        .subtract(zero(l.n("QTPENDENTE")));
                disponivel.merge(cod, disp, BigDecimal::add);
                pendente.merge(cod, zero(l.n("QTPEDIDA")), BigDecimal::add);
            }
        } catch (DataAccessException e) {
            log.warn("Analise da sugestao: falha ao ler PCEST: {}", e.getMostSpecificCause().getMessage());
        }

        for (Long c : cods) {
            r.put(c, new Estoque(unidades.get(c), disponivel.get(c), pendente.get(c)));
        }
        return r;
    }

    private static BigDecimal zero(BigDecimal v) {
        return Optional.ofNullable(v).orElse(BigDecimal.ZERO);
    }
}
