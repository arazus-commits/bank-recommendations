package bank_recommendations;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
/**
 * Репозиторий запросов к базе знаний о пользователях (H2).
 * <p>
 * Содержит SQL-запросы для динамических правил и кеширует результаты
 * подсчёта транзакций и сумм (Caffeine, TTL 10 минут).
 */

@Repository
public class RecommendationsRepository {

    private final JdbcTemplate jdbcTemplate;

    private record CountKey(UUID userId,String productType){}
    private record SumKey(UUID userId,String productType,String transactionType){}

    private final Cache<CountKey,Integer> countCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();

    private final Cache<SumKey,Double> sumCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();

    public RecommendationsRepository(@Qualifier("recommendationsJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Возвращает количество транзакций пользователя по продуктам указанного типа.
     * <p>
     * SQL выполняется только при промахе кеша {@code countCache}; повторные вызовы
     * с теми же аргументами отдают значение из памяти (TTL 10 минут, до 10 000 записей).
     * Ключ кеша — «пользователь + тип продукта».
     *
     * @param userId      идентификатор пользователя
     * @param productType тип продукта: {@code DEBIT}, {@code CREDIT}, {@code INVEST}, {@code SAVING}
     * @return количество транзакций; {@code 0}, если транзакций нет
     */

    public int getTransactionCount(UUID userId, String productType) {
        CountKey key = new CountKey(userId, productType);
        Integer count = countCache.get(key, k -> {
            String sql = """
                    SELECT COUNT(*) FROM transactions t
                    JOIN products p ON t.product_id = p.id
                    WHERE t.user_id = ? AND p.type = ?""";
            Integer result = jdbcTemplate.queryForObject(sql, Integer.class, k.userId(), k.productType());
            return result != null ? result : 0;
        });
        return count != null ? count : 0;
    }

    /**
     * Проверяет, есть ли у пользователя хотя бы одна транзакция по продуктам
     * указанного типа (запрос правила {@code USER_OF}).
     * <p>
     * Отдельного SQL-запроса не делает — результат берётся из кеша
     * {@link #getTransactionCount(java.util.UUID, String)}.
     *
     * @param userId      идентификатор пользователя
     * @param productType тип продукта
     * @return {@code true}, если транзакции по этому типу есть
     */

    public boolean hasProductType(UUID userId, String productType) {
        return getTransactionCount(userId, productType) > 0;
    }

    /**
     * Возвращает сумму транзакций указанного типа по продуктам указанного типа.
     * <p>
     * Результат кешируется в {@code sumCache} (ключ — «пользователь + тип продукта +
     * тип транзакции», TTL 10 минут). Используется правилами
     * {@code TRANSACTION_SUM_COMPARE} и {@code TRANSACTION_SUM_COMPARE_DEPOSIT_WITHDRAW}.
     *
     * @param userId          идентификатор пользователя
     * @param productType     тип продукта
     * @param transactionType тип транзакции: {@code DEPOSIT} или {@code WITHDRAW}
     * @return сумма транзакций; {@code 0.0}, если транзакций нет
     */

    public double getSumTransactionsAmount(UUID userId, String productType, String transactionType) {
        SumKey key = new SumKey(userId, productType, transactionType);
        Double sum = sumCache.get(key, k -> {
            String sql = "SELECT COALESCE(SUM(t.amount), 0) FROM transactions t JOIN products p ON t.product_id = p.id WHERE t.user_id = ? AND p.type = ? AND t.type = ?";
            Double result = jdbcTemplate.queryForObject(sql, Double.class, k.userId(), k.productType(), k.transactionType());
            return result != null ? result : 0.0;
        });
        return sum != null ? sum : 0.0;
    }

    /**
     * Сравнивает сумму транзакций заданного типа с константой
     * (запрос правила {@code TRANSACTION_SUM_COMPARE}).
     *
     * @param userId          идентификатор пользователя
     * @param productType     тип продукта
     * @param transactionType тип транзакции ({@code DEPOSIT} или {@code WITHDRAW})
     * @param operator        оператор: {@code >}, {@code <}, {@code =}, {@code >=}, {@code <=}
     * @param threshold       константа, с которой сравнивается сумма
     * @return результат сравнения; {@code false}, если оператор неизвестен
     */

    public boolean compareTransactionSum(UUID userId, String productType, String transactionType, String operator, int threshold) {
        double sum = getSumTransactionsAmount(userId, productType, transactionType);
        return switch (operator) {
            case ">" -> sum > threshold;
            case "<" -> sum < threshold;
            case "=" -> sum == threshold;
            case ">=" -> sum >= threshold;
            case "<=" -> sum <= threshold;
            default -> false;
        };
    }

    /**
     * Сравнивает сумму пополнений с суммой трат по продуктам одного типа
     * (запрос правила {@code TRANSACTION_SUM_COMPARE_DEPOSIT_WITHDRAW}).
     *
     * @param userId      идентификатор пользователя
     * @param productType тип продукта
     * @param operator    оператор: {@code >}, {@code <}, {@code =}, {@code >=}, {@code <=}
     * @return результат сравнения; {@code false}, если оператор неизвестен
     */

    public boolean compareDepositWithdraw(UUID userId, String productType, String operator) {
        double deposit = getSumTransactionsAmount(userId, productType, "DEPOSIT");
        double withdraw = getSumTransactionsAmount(userId, productType, "WITHDRAW");
        return switch (operator) {
            case ">" -> deposit > withdraw;
            case "<" -> deposit < withdraw;
            case "=" -> deposit == withdraw;
            case ">=" -> deposit >= withdraw;
            case "<=" -> deposit <= withdraw;
            default -> false;
        };
    }

    /**
     * Ищет полные имена пользователей по шаблону имени или фамилии.
     * <p>
     * SQL: {@code SELECT first_name || ' ' || last_name FROM users
     * WHERE first_name LIKE ? OR last_name LIKE ?}. Результат не кешируется.
     *
     * @param namePattern шаблон LIKE, например {@code "Ив%"}
     * @return список имён «Имя Фамилия»; пустой список, если ничего не найдено
     */

    public List<String> findUserNames(String namePattern) {
        String sql = """
            SELECT first_name || ' ' || last_name
            FROM users
            WHERE first_name LIKE ? OR last_name LIKE ?""";
        return jdbcTemplate.queryForList(sql, String.class, namePattern, namePattern);
    }

    /**
     * Находит идентификатор пользователя по полному имени «Имя Фамилия».
     * <p>
     * SQL: {@code SELECT id FROM users WHERE first_name || ' ' || last_name = ?}.
     * Если найдено несколько записей, возвращается первая. Результат не кешируется.
     *
     * @param fullName полное имя в формате {@code "Имя Фамилия"}
     * @return идентификатор пользователя или {@code null}, если не найден
     */

    public UUID findUserIdByName(String fullName) {
        String sql = """
            SELECT id FROM users
            WHERE first_name || ' ' || last_name = ?""";
        var ids = jdbcTemplate.queryForList(sql, UUID.class, fullName);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * Сбрасывает кеши запросов к базе знаний о пользователях
     * ({@code countCache} и {@code sumCache}).
     * <p>
     * Вызывайте после изменения данных в базе знаний, чтобы следующие запросы
     * перечитали значения из БД.
     */

    public void clearCaches() {
        countCache.invalidateAll();
        sumCache.invalidateAll();
    }
}
