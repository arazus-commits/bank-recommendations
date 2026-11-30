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
 * Репозиторий для доступа к базе данных транзакций (H2) и кеширования результатов запросов.
 * <p>
 * Использует {@link JdbcTemplate} для выполнения SQL-запросов и библиотеку Caffeine для кеширования
 * агрегированных данных (количество транзакций и суммы) с целью повышения производительности.
 */
@Repository
public class RecommendationsRepository {

    private final JdbcTemplate jdbcTemplate;

    // Ключи для кеша
    private record CountKey(UUID userId, String productType) {}
    private record SumKey(UUID userId, String productType, String transactionType) {}

    // Кеш для подсчета количества транзакций
    private final Cache<CountKey, Integer> countCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();

    // Кеш для суммирования транзакций
    private final Cache<SumKey, Double> sumCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();

    /**
     * Создает репозиторий рекомендаций.
     *
     * @param jdbcTemplate шаблон для работы с основной базой данных H2 (read-only)
     */
    public RecommendationsRepository(@Qualifier("recommendationsJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Возвращает количество транзакций пользователя по определенному типу продукта.
     * <p>
     * Результат кешируется, чтобы избежать повторных запросов к БД.
     *
     * @param userId      идентификатор пользователя
     * @param productType тип банковского продукта (например, DEBIT, SAVING)
     * @return количество транзакций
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
     * Проверяет, имеет ли пользователь хотя бы одну транзакцию по заданному типу продукта.
     *
     * @param userId      идентификатор пользователя
     * @param productType тип банковского продукта
     * @return {@code true}, если есть хотя бы одна транзакция; иначе {@code false}
     */
    public boolean hasProductType(UUID userId, String productType) {
        return getTransactionCount(userId, productType) > 0;
    }

    /**
     * Возвращает сумму всех транзакций пользователя по заданному типу продукта и типу операции.
     * <p>
     * Результат кешируется для оптимизации частых запросов при проверке динамических правил.
     *
     * @param userId          идентификатор пользователя
     * @param productType     тип банковского продукта
     * @param transactionType тип транзакции (DEPOSIT или WITHDRAW)
     * @return сумма транзакций (0.0, если транзакций нет)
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
     * Сравнивает сумму транзакций пользователя с заданным пороговым значением.
     *
     * @param userId          идентификатор пользователя
     * @param productType     тип продукта
     * @param transactionType тип транзакции
     * @param operator        оператор сравнения (>, <, =, >=, <=)
     * @param threshold       пороговое значение
     * @return {@code true}, если условие выполняется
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
     * Сравнивает общую сумму пополнений и списаний по заданному типу продукта.
     *
     * @param userId      идентификатор пользователя
     * @param productType тип продукта
     * @param operator    оператор сравнения (>, <, =, >=, <=)
     * @return {@code true}, если условие выполняется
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
     * Ищет имена и фамилии пользователей по частичному совпадению (используется для Telegram-бота).
     *
     * @param namePattern шаблон для поиска (например, "Иван")
     * @return список найденных полных имен
     */
    public List<String> findUserNames(String namePattern) {
        String sql = """
            SELECT first_name || ' ' || last_name
            FROM users
            WHERE first_name LIKE ? OR last_name LIKE ?""";
        return jdbcTemplate.queryForList(sql, String.class, namePattern, namePattern);
    }

    /**
     * Ищет уникальный идентификатор (UUID) пользователя по его точному полному имени.
     *
     * @param fullName полное имя (Имя Фамилия)
     * @return UUID пользователя или {@code null}, если не найден
     */
    public UUID findUserIdByName(String fullName) {
        String sql = """
            SELECT id FROM users
            WHERE first_name || ' ' || last_name = ?""";
        var ids = jdbcTemplate.queryForList(sql, UUID.class, fullName);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * Очищает все кеши репозитория (вызывается через эндпоинт /management/clear-caches).
     */
    public void clearCaches() {
        countCache.invalidateAll();
        sumCache.invalidateAll();
    }
}