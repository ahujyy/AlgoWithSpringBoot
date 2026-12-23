package algoPractice.addtionalPractice;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

public class CompactorPractice {

    static class InnerCompactorPractice {
        
        private String cmpCond1;
        private  InbedClass inbedClass;

        public String getCmpCond1(){
            return  cmpCond1;
        }

        public InbedClass getInbedClass(){
            return  inbedClass;
        }
        
    }

    static class InbedClass {

        private Date date1;
        private Date date2;

        public Date getDate1(){
            return  date1;
        }

        public Date getDate2(){
            return date2;
        }

    }


    public static void main(String[] args) {

        List<InnerCompactorPractice> lisPractices = new ArrayList<>();

        // 按cmpCond1 排序, 下面两个一样
        lisPractices.sort(Comparator.comparing(InnerCompactorPractice :: getCmpCond1));
        lisPractices.sort( (t1, t2)-> t1.getCmpCond1().compareTo(t2.getCmpCond1()));
        //按cmpCond1 倒排
        lisPractices.sort(Comparator.comparing(InnerCompactorPractice::getCmpCond1).reversed());


        // 按 date1 排序， comparing 接收转换的 function， 上面 InnerCompactorPractice :: getCmpCond1 中的 InnerCompactorPractice告诉了入参类型，
        // 而这里lambda 需要明确类型InnerCompactorPractice。
       lisPractices.sort(Comparator.comparing( (InnerCompactorPractice t)->t.getInbedClass().getDate1()) ); 
       //Comparator reversed 会用装饰者模式创建新的Comparator， override compare 方法
       lisPractices.sort(Comparator.comparing( (InnerCompactorPractice t)->t.getInbedClass().getDate1()).reversed() ); 

       //等效于上面的 按 date1 倒排， Comparator comparing 把转换 function 应用于 Comparator.reverseOrder()创建的反向排序Comparator，构成一个新的Comparator
       lisPractices.sort(Comparator.comparing( (InnerCompactorPractice t)->t.getInbedClass().getDate1(), Comparator.reverseOrder()  ) ); 


       // 先按date1 排序， 如果 date1 相等， 再按date2 排序， 第一个comparing 得出按date1 排序的Comparator1， thenComparing 随后 得出按date2 排序的Comparator2，
       // 最后 新建Comparator3， 它先运行Comparator1 的 compare ，如果结果为 0（相等），就返回Comparator2 的 compare 结果。
       lisPractices.sort(
        Comparator.comparing( (InnerCompactorPractice t)-> t.getInbedClass().getDate1() )
        .thenComparing( (InnerCompactorPractice t)-> t.getInbedClass().getDate2())
        );

        // 先按date1 降序，然后按date1 升序
        lisPractices.sort(
            Comparator.comparing( (InnerCompactorPractice t)-> t.getInbedClass().getDate1(),  Comparator.reverseOrder())
            .thenComparing( (InnerCompactorPractice t)-> t.getInbedClass().getDate2())
            );

        //按date1 升序， 空 date1 放在最后。 nullsLast 表示空的放在非空的后面。
        // Comparator.nullsLast(Comparator.naturalOrder()) 就是外出处理 null 的Comparator 内部包装了一个 默认顺序的 Comparator， 当c1 和 c2 都非空的时候由这个Comparator处理。
        lisPractices.sort(
                Comparator.comparing( (InnerCompactorPractice t)-> t.getInbedClass().getDate1(),  Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing( (InnerCompactorPractice t)-> t.getInbedClass().getDate2())
                );


        //Comparator.comparing(Function) 和 Comparator.comparing(Function，Comparator ) 的区别：
        // comparing(Function) 直接新建一个Comparator， c1 和 c2 转换后直接 c1_t.compareTo(c2_t) 就是默认升序
        // comparing(Function，Comparator ) 直接新建一个Comparator， 这个Comparator 调用 入参Comparator的 compare（c1_t， c2_t）, 逻辑由入参Comparator定义。



        Map<Integer,Integer> mapInt = new HashMap<Integer,Integer>();
        List<Map.Entry<Integer, Integer>> entriesList = new ArrayList<>();
        entriesList.addAll(mapInt.entrySet());

        entriesList.sort( (Map.Entry<Integer, Integer> a, Map.Entry<Integer, Integer> b) -> {
            if(!a.getValue().equals(b.getValue())){
                return b.getValue().compareTo(a.getValue()); // 按 value 降序排列
            }else{
                return a.getKey().compareTo(b.getKey()); // value 相等，按key 升序。
            }

        });

        // 上面的等价于下面：
        entriesList.sort(Comparator.comparingInt(Map.Entry<Integer, Integer>::getValue).reversed().thenComparing(Map.Entry<Integer, Integer>::getKey));
        /**
         * Java 排序（TimSort / List.sort）看的是 cmp = comparator.compare(a, b) 的符号：
         *  cmp < 0：a 应该排在 b 前面。
         *  cmp > 0：a 应该排在 b 后面。
         *  cmp == 0：两者等价（TimSort 保证稳定性，原相对顺序不变）。
         */


        

        // 如果要 top 3，把上面的 list 改用最大小堆,  目标value降序，key 升序， 那么堆是最小堆，保存 3 个最大数，顶端是 3 个中最小的, 也就是说PriorityQueue内部要升序，就是默认的，不用反过来， 但是 key 要反过来。
        //  Comparator.reverseOrder() 放在方法里面这时候就很管用了。
        int k = 3;
        Comparator<Map.Entry<Integer,Integer>> cpt = Comparator.comparingInt(Map.Entry<Integer,Integer>::getValue).thenComparing(Map.Entry<Integer,Integer>::getKey, Comparator.reverseOrder());
        PriorityQueue<Map.Entry<Integer,Integer>> heap = new PriorityQueue<>(k, cpt);
        for(Map.Entry<Integer,Integer> en: mapInt.entrySet()){
            if(heap.size()< k){
                heap.offer(en);
            }else if(cpt.compare(en, heap.peek()) >0 ){ //升序大于 0，说明要比堆顶元素要排前面，入选堆
                heap.poll();
                heap.offer(en);

            }
        }       

        List<Map.Entry<Integer,Integer>> listFromHeap = new ArrayList<>(heap);
        listFromHeap.sort(Comparator.comparing(Map.Entry<Integer,Integer>::getValue).reversed().thenComparing(Map.Entry<Integer,Integer>::getKey));

        // PriorityQueue 只是顶端元素最大或者最小，TreeMap 按中序遍历是有序的。

        // map 排序 上面是转为 collection 到 set ，然后 list 排序。 可以直接用 stream 的排序，stream 也是缓存所有元素然后排序
        mapInt.entrySet().stream()
        .sorted( Comparator.comparing(Map.Entry<Integer,Integer>::getValue, Comparator.reverseOrder()).thenComparing(Map.Entry<Integer,Integer>::getKey))
        .limit(k)
        .toList();




        /**
         * Stream 构造
         * 1，Collection::stream(), 所有子类，包括 List（ArrayList/LinkedList）、Set（HashSet/TreeSet）、Queue/Deque（PriorityQueue/ArrayDeque）都可以直接 .stream() 或 .parallelStream()
         * 2，数组：Arrays.stream(arr) 或 Stream.of(a, b, c)
         * 3，I/O 与字符串：Files.lines(path)、str.chars()
         * 4，生成器：IntStream.range(0, 10)、Stream.iterate(...)、Stream.generate(...)
         * Map 不能直接构造 stream，因为它有三个面： map.entrySet().stream()，  map.keySet().stream()， map.values().stream()
         * 
         * 
         * Stream.toList 是 java16 加的接口默认方法，原来只能 collect(Collectors.toList()) /collect(Collectors.toCollection(ArrayList::new))  后面两个都是返回了可变的 ArrayList， 
         * toCollection 里面也可以 LinkedList::new 这样可以控制返回具体的示例， Stream.toList 返回的是不可变内部实现的 list。
         * Stream 其他常用 API：   过滤是无状态的， 但是排序，去重都是有状态的（集满元素）
         *      filter、map、flatMap （过滤） 
         *      peek、distinct、sorted、limit、skip（观察去重重排序） 
         *      collect、toList()、reduce、count、min/max（收集规约） 
         *      findFirst、findAny、anyMatch、allMatch、noneMatch （短路匹配与查找）
         * 
         * 
         * Collectors 是 Collector 的工具类，生成的 Collector 配合 collect 方法给 stream 收口， 
         * Stream::collect()参数可以是Collector， 也可以是拆分为三个组件（可以查看Stream的 collect 重载方法）： supplier 来提供容器， accumulator 来提供怎么样把元素放进容器， combiner 并行时(parallelStream)，怎么把两个子容器合并成一个.
         * Collectors 典型的工厂方法：toCollection, toList, toMap, toSet, groupingBy,partitioningBy, joining, counting 见Collectors类注释部分。配合 collect 返回了 Collection list map set 等。这样 list 和 map 之间可以通过 stream 转换。
         * 
         */
        List<MediaItem> catalog = List.of(
            new MediaItem("1", " Dune ", MediaType.MOVIE, Set.of("Sci-Fi", "Action"), 5000, 4.6),
            new MediaItem("2", "Heat", MediaType.MOVIE, Set.of("ACTION", "Crime"), 1200, 4.5),
            new MediaItem("3", "Dark", MediaType.SHOW, Set.of("sci-fi", "Mystery"), 800, 4.8),
            new MediaItem("4", "Low", MediaType.SONG, Set.of("Pop"), 50, 2.1)
        );

        // 1. filter + map + sorted + toList：清洗标题并按热度取前 2
        List<String> topTitles = catalog.stream()
                .filter(item -> item.viewCount() >= 100)
                .sorted(Comparator.comparingLong(MediaItem::viewCount).reversed())
                .limit(2)
                .map(item -> item.title().trim())
                .toList();

        // 2. flatMap：把每条记录的 tags 拍平成单层流，做大小写归一化与去重
        List<String> normalizedTags = catalog.stream()
                .filter(item -> Double.isFinite(item.rating()) && item.rating() >= 4.0)
                .flatMap(item -> item.tags().stream())
                .map(tag -> tag.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .sorted()
                .toList();

        // 3. groupingBy + 下游 Collector：按类型分组并统计条目数，外层用 TreeMap 保证键有序
        Map<MediaType, Long> countByType = catalog.stream()
                .collect(Collectors.groupingBy(
                        MediaItem::type,
                        TreeMap::new,
                        Collectors.counting()
                ));

        // 4. reduce：计算总播放量（无状态折叠，也可用 mapToLong(...).sum()）
        long totalViews = catalog.stream()
                .mapToLong(MediaItem::viewCount)
                .sum();

        // 5. 短路查找：是否存在高分剧集
        boolean hasHighRatedShow = catalog.stream()
                .anyMatch(item -> item.type() == MediaType.SHOW && item.rating() >= 4.7);

        System.out.println(topTitles);
        System.out.println(normalizedTags);
        System.out.println(countByType);
        System.out.println(totalViews);
        System.out.println(hasHighRatedShow);


        //String 的自然升序排 写法
        List<String> strL = new ArrayList<>();
        strL.sort(Comparator.comparing(String::toString));
        strL.sort(null);
        Collections.sort(strL);
        strL.sort(Comparator.naturalOrder());
        strL.sort(String::compareTo); // String::compareTo  适配 Comparator的 int compare(T o1, T o2) 方法。 o1第一个参数作为调用方，后面的参数给依次传给该调用方法。也就是 (o1,02) ->o1.compareTo(b)

        //静态方法引用Integer::parseInt  和  特定对象实例方法引用 例子
        List<String> rawScores = List.of("85", "92", "78", "100");

        rawScores.stream()
        .map(Integer::parseInt)       // 1. 静态方法引用：s -> Integer.parseInt(s)
        .forEach(System.out::println); // 2. 特定对象实例方法引用：n -> System.out.println(n)


        //Map comput
        Map<String, List<String>> tm = new HashMap<>();
        String key = "testKey";
        // 写入
        List<String> keyResutList = tm.computeIfAbsent(key,  ky -> new ArrayList<String>() );
        keyResutList.add("testValue");
        // 读取
        tm.getOrDefault(key, List.of());
        // merge
        ArrayList<String> newValue = new ArrayList<>(List.of("str1", "str2")); //List.of 是不可变的 list
        tm.merge(key, newValue, (old, vl)-> {old.addAll(vl); return  old; });

        //删除
        tm.remove(key, newValue);// 会比较值是否 equals newValue ，相等才会删。
    }   


    public enum MediaType {
        MOVIE, SHOW, PODCAST, SONG
    }

    public record MediaItem(
            String id,
            String title,
            MediaType type,
            Set<String> tags,
            long viewCount,
            double rating
    ) {}

}
