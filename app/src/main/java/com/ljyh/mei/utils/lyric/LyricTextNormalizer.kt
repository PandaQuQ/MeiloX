package com.ljyh.mei.utils.lyric

import java.text.Normalizer
import java.util.Locale

/**
 * Language-universal text normalization and similarity utilities shared by catalog
 * matching and lyric timeline alignment.
 *
 * Uses Unicode NFKC, case folding, HTML tag stripping, Japanese iteration-mark (`々`)
 * expansion, Katakana-to-Hiragana folding, and a deterministic BMP Traditional/Shinjitai
 * to Simplified Han canonicalization table (identical on Android and JVM unit tests).
 */
internal object LyricTextNormalizer {
    private val htmlTags = Regex("<[^>]+>")
    private val whitespace = Regex("""\s+""")
    private val punctuation = Regex("""[\p{P}\p{Z}\s]+""")
    private val rolePrefix = Regex("""^(?:【[^】]{1,15}】|[\p{L}\p{N}]{1,12}\s*[:：])\s*""")
    private val inlineReading = Regex("""(?<=[\p{IsHan}々])[(\[《][\p{IsHiragana}\p{IsKatakana}ー]{1,10}[)\]》]""")
    private val standaloneRoleLabel = Regex("""^[\p{L}\p{N}]{1,12}\s*[:：]$""")
    private val creditLinePrefix = Regex(
        """^(?:作[词詞曲]|填[词詞]|[编編]曲|演唱|原唱|翻唱|[词詞]曲|[词詞曲]|歌[词詞]翻[译譯]|歌|唄|制[作片](?:人)?|监制|監製|錄音|录音|录制|錄製|混音|母[带帶]|和[声聲]|出品|[发發]行|版[权權]|歌手|专辑|專輯|原曲|収録|收录|サークル|""" +
            """Lyrics?|Lyricist|Composer|Arranger|Arrangement|Arranged(?:\s+by)?|Vocal(?:s)?|Vo\.?|Singer|Album|Producer|Produced(?:\s+by)?|Music(?:\s+by)?|Written(?:\s+by)?|Mix(?:ing|ed\s+by)?|Master(?:ing|ed\s+by)?|Original|Circle)\s*[:：]""",
        RegexOption.IGNORE_CASE,
    )
    private val lyricPlaceholders = setOf(
        "暂无歌词", "暫無歌詞", "纯音乐，请欣赏", "純音樂，請欣賞", "没有歌词", "沒有歌詞",
        "纯音乐 请欣赏", "純音樂 請欣賞", "此歌曲为没有填词的纯音乐，请您欣赏",
    )

    // Sorted BMP-only (UTF-16 1-to-1) Traditional Chinese + Japanese Shinjitai source code units.
    private val hanSource: CharArray = (
        "丟両並乗乾亀亂亙亜亞仏仮伝佇佈佔併來侖価侶侷俁係俔俠俬俱倀倆倈倉個們倖倣倫倹偉側偵偽傑傖傘備傢傭傯傳傴債傷傾僂僅僇僉僑僕僞僥僨僱價儀儂億儈儉儐儔儕儘償優儲儷儸儺" +
        "儻儼兇兌児兒兗內兩円冊冪凈凍凜処凱別刪剄則剋剎剗剛剝剣剤剮剰剴創剷劃劇劉劊劌劍劏劑劚労効勁動勗務勛勝勞勢勧勩勱勲勳勵勸勻匭匯匱區協単卹卻厙厠厭厲厳厴參叄叢吒吢吳" +
        "吶呂咷咼員唄唚唸問啓啞啟啢喎喚喨喪喫喬單喲営嗆嗇嗊嗎嗚嗩嗶嘆嘍嘔嘖嘗嘜嘩嘮嘯嘰嘵嘸嘽噓噚噝噠噥噦噯噲噴噸噹嚀嚇嚌嚐嚕嚙嚥嚦嚨嚮嚲嚳嚴嚶囀囁囂囅囈囉囍囑囓団囪囲図" +
        "圇國圍圏園圓圖團圧垵埡埰執堅堊堖堝堯報場塁塊塋塏塒塗塚塢塤塩塵塹墊増墜墮墳墶墻墾壇壊壋壌壎壓壘壙壚壜壞壟壠壢壩壪壯壱売壺壼壽変夠夢夥夾奐奧奨奩奪奬奮奼妝姊姍姦姪" +
        "娛婁婦婭媧媯媼媽嫋嫗嫵嫻嫿嬀嬃嬈嬋嬌嬙嬝嬡嬢嬤嬪嬰嬸孃孌孫學孿実宮寛寢實寧審寫寬寵寶対専尅將專尋對導尷屆屍屓屜屢層屨屬岡峴島峽崍崑崗崙崢崬嵐嶁嶄嶇嶔嶗嶠嶢嶧嶨嶮" +
        "嶴嶸嶺嶼巋巒巔巖巰帥師帯帰帳帶幀幃幗幘幟幣幫幬幹幾庁広庫廁廂廃廄廈廎廚廝廟廠廡廢廣廩廬廳廻弁弐弒弔弳張強弾彆彈彌彎彙彞彠彥彿後徑従從徠復徬徳徴徵徹応恆恥恵悅悞悩" +
        "悪悳悵悶悽惡惱惲惻愛愜愨愴愷愾慄慇態慍慘慚慟慣慤慪慫慮慳慶慼慾憂憊憐憑憒憖憚憤憫憮憲憶懃懇應懌懍懐懞懟懣懨懮懲懶懷懸懺懼懾戀戇戔戦戧戩戯戰戱戲戶戻払抜択拋拝拠拡" +
        "挙挩挾挿捜捨捫捲掃掄掗掙掛採掲揀揚換揮揺搆損搖搗搥搧搨搵搶搾摀摂摑摜摟摯摳摶摺摻撃撈撏撐撓撚撝撟撢撣撥撫撲撳撻撾撿擁擄擇擊擋擓擔據擠擣擬擯擰擱擲擴擷擺擻擼擾攄攆" +
        "攏攔攖攙攛攜攝攢攣攤攪攬敗敘敵數斂斃斆斉斎斕斬斷於昇時晉晝暁暈暉暘暢暦暫暱曄曆曇曉曏曖曠曨曬書會朧東枒柵栄桜桟桿梔梘條梟梲棄棖棗棟棡棧棲棶椏検楊楓楨業極楽榖榪榮" +
        "榲榿構槍槓槖様槤槧槨槳樁樂樅樑樓標樞樣権樸樹樺橈橋機橢橫檁檉檔檜檝檟檢檣檮檯檳檸檻櫃櫓櫚櫛櫝櫞櫟櫥櫧櫨櫪櫫櫬櫱櫳櫸櫺櫻欄權欏欒欖欞欵欽歎歐歓歛歟歡歯歲歴歷歸歿殘" +
        "殞殤殨殫殮殯殰殲殺殼毀毆毬毿氂氈氌気氣氫氬氳氹氾汎汙決沍沒沖沢況洩洶浄浜浹涇涙涼淒淚淥淨淪淵淶淺済渋渙減渢渦測渾湊湞湧湯満溈準溝溫溮溳溼滄滅滌滎滝滬滯滲滷滸滻滾" +
        "滿漁漊漚漢漣漬漲漵漸漿潁潑潔潙潛潤潯潰潷潿澀澆澇澐澗澠澤澦澩澮澱濁濃濕濘濚濜濟濤濫濬濰濱濺濼濾瀂瀅瀆瀇瀉瀋瀏瀕瀘瀝瀟瀠瀦瀧瀨瀬瀰瀲瀾灃灄灑灕灘灝灠灣灤灧災為烏烴" +
        "焔無焼煉煒煙煢煥煩煬煱熅熒熗熱熲熾燁燄燈燉燐燒燙燜營燦燬燭燴燶燻燼燾燿爍爐爛爭爲爺爾牀牆牋牘牽犖犠犢犧狀狹狽猙猟猶猻獁獃獄獅獎獣獨獪獫獮獰獱獲獵獷獸獺獻獼玀現琺" +
        "琿瑋瑒瑣瑤瑩瑪瑯瑲璉璡璣璦璫環璵璽瓊瓏瓔瓚甌甕產産畝畢畫異畳當疇疊痀痙痠痾瘂瘋瘍瘓瘞瘡瘧瘮瘲瘺瘻療癆癇癉癒癘癟癡癢癤癥癧癩癬癭癮癰癱癲発發皁皚皰皸皺盃盜盞盡監盤" +
        "盧盪県眞眥眾睏睜睞睪瞇瞘瞜瞞瞭瞶瞼矓矚矯砕砲硏硜硤硨硯碩碭碸確碼磑磚磣磧磯磽磾礄礆礎礙礡礦礪礫礬礮礱祕祿禍禎禕禡禦禪禮禰禱禿秈稅稈稏稜稟種稱穀穂穇穌積穎穏穠穡穢" +
        "穩穫穭窩窪窮窯窵窶窺竄竅竇竈竊竜竪競筆筍筧筴箇箋箎箏箝節範築篋篔篤篩篳簀簆簍簞簡簣簫簷簹簽簾籃籌籐籙籛籜籟籠籤籩籪籬籮籲粋粛粧粵糝糞糧糰糲糴糶糸糹糾紀紂約紅紆紇" +
        "紈紉紋納紐紓純紕紖紗紘紙級紛紜紝紡紬紮細紱紲紳紵紹紺紼紿絀終絃組絅絆経絎結絕絛絝絞絡絢給絨絰統絲絳絵絶絹綁綃綆綈綉綌綏綐綑經継続綜綞綠綢綣綫綬維綯綰綱網綳綴綵綸" +
        "綹綺綻綽綾綿緄緇緊緋総緑緒緓緔緗緘緙線緝緞締緡緣緦編緩緬緯緱緲練緶緹緻縁縄縈縉縊縋縐縑縕縗縛縝縞縟縣縦縧縫縭縮縱縲縳縴縵縶縷縹總績繃繅繆繊繒織繕繚繞繡繢繩繪繫繭" +
        "繮繯繰繳繸繹繼繽繾繿纈纊續纍纏纓纔纖纘纜缶缽罃罈罌罎罣罰罵罷羅羆羈羋羣羥羨義羶習翫翬翹翺翽耬耮聖聞聯聰聲聳聴聵聶職聹聽聾肅脅脈脛脣脫脳脹腎腖腡腦腫腳腸膃膕膚膞膠" +
        "膩膽膾膿臉臍臏臓臘臚臟臠臢臥臨臺與興舉舊舎舖舗艙艤艦艫艱艶艷芸芻苎苧茲荊荘荳莊莖莢莧菓華菸萇萊萬萵葉葒著葤葦葯葷蒐蒓蒔蒞蒼蓀蓆蓋蓮蓯蓽蔔蔞蔣蔥蔦蔭蔴蔵蕁蕆蕎蕒蕓" +
        "蕕蕘蕢蕩蕪蕭蕷薀薈薊薌薑薔薘薟薦薩薫薬薳薴薺藉藍藎藝藥藪藭藴藶藷藹藺蘀蘄蘆蘇蘊蘋蘚蘞蘢蘭蘺蘿虆處虛虜號虧虯蛍蛺蛻蜆蝕蝟蝦蝨蝸螄螞螢螮螻螿蟄蟈蟎蟣蟬蟯蟲蟶蟻蠅蠆蠍" +
        "蠐蠑蠔蠟蠣蠧蠨蠱蠶蠻衆衊術衚衛衝袞袴裊裏補裝裡製複褌褘褲褳褸褻襇襏襖襝襠襤襪襬襯襲襴覇覈見覎規覓視覘覚覡覥覦覧親覬覯覲観覷覺覽覿觀觴觶觸訁訂訃計訊訌討訐訒訓訕訖" +
        "託記訛訝訟訢訣訥訩訪設許訳訴訶診註証詁詆詎詐詒詔評詖詗詘詛詞詠詡詢詣試詩詫詬詭詮詰話該詳詵詼詿誄誅誆誇誌認誑誒誕誘誚語誠誡誣誤誥誦誨說説読誰課誶誹誼誾調諂諄談諉" +
        "請諍諏諑諒論諗諛諜諝諞諡諢諤諦諧諫諭諮諱諳諶諷諸諺諼諾謀謁謂謄謅謊謎謐謔謖謗謙謚講謝謠謡謨謫謬謭謳謹謾譁譅證譎譏譖識譙譚譜譟譫譯議譲譴護譸譽譾讀讃變讋讌讎讒讓讕" +
        "讖讚讜讞豈豊豎豐豔豬豶貍貓貙貝貞貟負財貢貧貨販貪貫責貯貰貲貳貴貶買貸貺費貼貽貿賀賁賂賃賄賅資賈賊賑賒賓賕賙賚賛賜賞賠賡賢賣賤賦賧質賫賬賭賰賴賵賸賺賻購賽賾贄贅贇" +
        "贈贊贋贍贏贐贓贔贖贗贛贜赬趕趙趨趲跡跤跼踐踡踰踴蹌蹕蹟蹣蹤蹧蹺躂躉躊躋躍躑躒躓躕躚躡躥躦躪軀車軋軌軍軑軒軔軛軟転軤軫軲軸軹軺軻軼軽軾較輅輇輈載輊輒輓輔輕輛輜輝輞" +
        "輟輥輦輩輪輬輯輳輸輻輾輿轀轂轄轅轆轉轍轎轔轝轟轡轢轤辦辭辮辯農辺迴逓逕這連週進遅遊運過達違遙遜遞遠適遯遲遷選遺遼邁還邇邊邏邐郟郵郷鄆鄉鄒鄔鄖鄧鄭鄰鄲鄴鄶鄺酇酈酔" +
        "醃醖醜醞醫醬醱醸醼釀釁釃釅釈釋釐釒釓釔釕釗釘釙針釣釤釦釧釩釵釷釹釺鈀鈁鈃鈄鈈鈉鈍鈎鈐鈑鈒鈔鈕鈞鈣鈥鈦鈧鈮鈰鈳鈴鈷鈸鈹鈺鈽鈾鈿鉀鉄鉅鉈鉉鉋鉍鉑鉕鉗鉚鉛鉞鉢鉤鉦鉨鉬" +
        "鉭鉱鉶鉸鉺鉻鉿銀銃銅銍銑銓銖銘銚銛銜銠銣銥銦銨銩銪銫銬銭銱銲銳銷銹銻銼鋁鋃鋅鋇鋌鋏鋒鋙鋝鋟鋣鋤鋥鋦鋨鋩鋪鋭鋮鋯鋰鋱鋳鋶鋸鋼錁錄錆錇錈錏錐錒錕錘錙錚錛錟錠錡錢錦錨" +
        "錩錫錬錮錯録錳錶錸鍀鍁鍃鍆鍇鍈鍊鍋鍍鍔鍘鍚鍛鍠鍤鍥鍩鍬鍰鍵鍶鍺鍾鎂鎄鎇鎊鎔鎖鎗鎘鎚鎛鎡鎢鎣鎦鎧鎩鎪鎬鎮鎰鎲鎳鎵鎶鎸鎿鏃鏇鏈鏌鏍鏐鏑鏗鏘鏜鏝鏞鏟鏡鏢鏤鏨鏰鏵鏷鏹鏺" +
        "鏽鐃鐋鐐鐒鐓鐔鐘鐙鐝鐠鐦鐧鐨鐫鐮鐯鐲鐳鐵鐶鐸鐺鐿鑄鑈鑊鑌鑑鑒鑔鑕鑞鑠鑣鑥鑭鑰鑱鑲鑷鑹鑼鑽鑾鑿钁長門閂閃閆閈閉開閌閎閏閑閒間閔閘閡関閣閥閧閨閩閫閬閭閱閲閶閹閻閼閽" +
        "閾閿闃闆闇闈闊闋闌闍闐闒闓闔闕闖闘關闞闠闡闢闤闥阨阪陘陝陞陣陰陳陸険陽隄隉隊階隕際隠隨險隱隴隷隸隻雋雑雖雙雛雜雞離難雲電霊霑霢霧霽靂靄靆靈靉靚靜靦靨靷鞀鞏鞝鞽韁" +
        "韃韉韋韌韍韓韙韜韞韮韻響頁頂頃項順頇須頊頌頎頏預頑頒頓頗領頜頡頤頦頭頮頰頲頴頷頸頹頻頼頽顆題額顎顏顒顓顔顕願顙顛類顢顥顧顫顬顯顰顱顳顴風颭颮颯颱颳颶颸颺颻颼飀飄" +
        "飆飈飛飠飢飣飥飩飪飫飭飯飲飴飼飽飾飿餃餄餅餉養餌餎餏餑餒餓餕餖餘餚餛餜餞餡館餬餱餳餵餶餷餺餼餽餾餿饁饃饅饈饉饊饋饌饑饒饗饜饞饢馬馭馮馱馳馴馹駁駅駆駐駑駒駔駕駘駙" +
        "駛駝駟駡駢駭駰駱駸駿騁騂騅騌騍騎騏騒験騖騙騤騧騫騭騮騰騶騷騸騾驀驁驂驃驄驅驊驌驍驏驕驗驚驛驟驢驤驥驦驪驫骯髄髏髒體髕髖髪髮鬀鬆鬍鬚鬢鬥鬧鬨鬩鬭鬮鬱鬹魎魘魚魛魢魨" +
        "魯魴魷魺鮁鮃鮊鮋鮍鮎鮐鮑鮒鮓鮚鮜鮝鮞鮣鮦鮪鮫鮭鮮鮳鮶鮺鯀鯁鯇鯉鯊鯒鯔鯕鯖鯛鯝鯡鯢鯤鯧鯨鯪鯫鯰鯴鯷鯽鯿鰁鰂鰃鰆鰈鰉鰍鰏鰐鰒鰓鰜鰟鰠鰣鰥鰧鰨鰩鰭鰮鰱鰲鰳鰵鰷鰹鰺鰻鰼" +
        "鰾鱂鱅鱈鱉鱒鱔鱖鱗鱘鱝鱟鱠鱣鱤鱧鱨鱭鱯鱷鱸鱺鳥鳧鳩鳬鳲鳳鳴鳶鳾鴆鴇鴉鴒鴕鴛鴝鴞鴟鴣鴦鴨鴯鴰鴴鴷鴻鴿鵁鵂鵃鵐鵑鵒鵓鵜鵝鵠鵡鵪鵬鵮鵯鵲鵷鵾鶄鶇鶉鶊鶏鶓鶖鶘鶚鶡鶥鶩鶪" +
        "鶬鶯鶲鶴鶹鶺鶻鶼鷀鷁鷂鷄鷈鷊鷓鷖鷗鷙鷚鷥鷦鷫鷯鷲鷳鷸鷹鷺鷽鷿鸂鸇鸌鸏鸕鸘鸚鸛鸝鸞鹵鹹鹺鹼鹽麗麤麥麩麯麴麵麺麼麽黃黌黒黙點黨黲黴黶黷黽黿鼇鼈鼉鼕鼴齊齋齎齏齒齔齕齗" +
        "齙齜齟齠齡齢齣齦齧齩齪齬齲齶齷龍龎龐龑龔龕龜"
    ).toCharArray()

    // Corresponding BMP-only Simplified Han canonical code units.
    private val hanTarget: CharArray = (
        "丢两并乘干龟乱亘亚亚佛假传伫布占并来仑价侣局俣系伣侠私具伥俩俫仓个们幸仿伦俭伟侧侦伪杰伧伞备家佣偬传伛债伤倾偻仅戮佥侨仆伪侥偾雇价仪侬亿侩俭傧俦侪尽偿优储俪㑩傩" +
        "傥俨凶兑儿儿兖内两圆册幂净冻凛处凯别删刭则克刹刬刚剥剑剂剐剩剀创铲划剧刘刽刿剑㓥剂㔉劳效劲动勖务勋胜劳势劝勚劢勋勋励劝匀匦汇匮区协单恤却厍厕厌厉严厣参叁丛咤吣吴" +
        "呐吕啕呙员呗吣念问启哑启唡㖞唤亮丧吃乔单哟营呛啬唝吗呜唢哔叹喽呕啧尝唛哗唠啸叽哓呒啴嘘㖊咝哒哝哕嗳哙喷吨当咛吓哜尝噜啮咽呖咙向亸喾严嘤啭嗫嚣冁呓啰禧嘱啮团囱围图" +
        "囵国围圈园圆图团压埯垭采执坚垩垴埚尧报场垒块茔垲埘涂冢坞埙盐尘堑垫增坠堕坟垯墙垦坛坏垱壤埙压垒圹垆坛坏垄垅坜坝塆壮壹卖壶壸寿变够梦伙夹奂奥奖奁夺奖奋姹妆姐姗奸侄" +
        "娱娄妇娅娲妫媪妈袅妪妩娴婳妫媭娆婵娇嫱袅嫒娘嬷嫔婴婶娘娈孙学孪实宫宽寝实宁审写宽宠宝对专克将专寻对导尴届尸屃屉屡层屦属冈岘岛峡崃昆岗仑峥岽岚嵝崭岖嵚崂峤峣峄峃崄" +
        "岙嵘岭屿岿峦巅岩巯帅师带归帐带帧帏帼帻帜币帮帱干几厅广库厕厢废厩厦庼厨厮庙厂庑废广廪庐厅回辩贰弑吊弪张强弹别弹弥弯汇彝彟彦佛后径从从徕复彷德征征彻应恒耻惠悦悮恼" +
        "恶德怅闷凄恶恼恽恻爱惬悫怆恺忾栗殷态愠惨惭恸惯悫怄怂虑悭庆戚欲忧惫怜凭愦慭惮愤悯怃宪忆勤恳应怿懔怀蒙怼懑恹忧惩懒怀悬忏惧慑恋戆戋战戗戬戏战戏戏户戾拂拔择抛拜据扩" +
        "举捝挟插搜舍扪卷扫抡挜挣挂采揭拣扬换挥摇构损摇捣捶扇拓揾抢榨捂摄掴掼搂挚抠抟折掺击捞挦撑挠捻㧑挢掸掸拨抚扑揿挞挝捡拥掳择击挡㧟担据挤捣拟摈拧搁掷扩撷摆擞撸扰摅撵" +
        "拢拦撄搀撺携摄攒挛摊搅揽败叙敌数敛毙敩齐斋斓斩断于升时晋昼晓晕晖旸畅历暂昵晔历昙晓向暧旷昽晒书会胧东丫栅荣樱栈杆栀枧条枭棁弃枨枣栋㭎栈栖梾桠检杨枫桢业极乐谷杩荣" +
        "榅桤构枪杠橐样梿椠椁桨桩乐枞梁楼标枢样权朴树桦桡桥机椭横檩柽档桧楫槚检樯梼台槟柠槛柜橹榈栉椟橼栎橱槠栌枥橥榇蘖栊榉棂樱栏权椤栾榄棂款钦叹欧欢敛欤欢齿岁历历归殁残" +
        "殒殇㱮殚殓殡㱩歼杀壳毁殴球毵牦毡氇气气氢氩氲凼泛泛污决冱没冲泽况泄汹净滨浃泾泪凉凄泪渌净沦渊涞浅济涩涣减沨涡测浑凑浈涌汤满沩准沟温浉涢湿沧灭涤荥泷沪滞渗卤浒浐滚" +
        "满渔溇沤汉涟渍涨溆渐浆颍泼洁沩潜润浔溃滗涠涩浇涝沄涧渑泽滪泶浍淀浊浓湿泞溁浕济涛滥浚潍滨溅泺滤澛滢渎㲿泻沈浏濒泸沥潇潆潴泷濑濑弥潋澜沣滠洒漓滩灏漤湾滦滟灾为乌烃" +
        "焰无烧炼炜烟茕焕烦炀㶽煴荧炝热颎炽烨焰灯炖磷烧烫焖营灿毁烛烩㶶熏烬焘耀烁炉烂争为爷尔床墙笺牍牵荦牺犊牺状狭狈狰猎犹狲犸呆狱狮奖兽独狯猃狝狞㺍获猎犷兽獭献猕猡现珐" +
        "珲玮玚琐瑶莹玛琅玱琏琎玑瑷珰环玙玺琼珑璎瓒瓯瓮产产亩毕画异叠当畴叠佝痉酸疴痖疯疡痪瘗疮疟瘆疭瘘瘘疗痨痫瘅愈疠瘪痴痒疖症疬癞癣瘿瘾痈瘫癫发发皂皑疱皲皱杯盗盏尽监盘" +
        "卢荡县真眦众困睁睐睾眯眍䁖瞒了瞆睑眬瞩矫碎炮研硁硖砗砚硕砀砜确码硙砖碜碛矶硗䃅硚硷础碍礴矿砺砾矾炮砻秘禄祸祯祎祃御禅礼祢祷秃籼税秆䅉棱禀种称谷穗䅟稣积颖稳秾穑秽" +
        "稳获稆窝洼穷窑窎窭窥窜窍窦灶窃龙竖竞笔笋笕䇲个笺篪筝钳节范筑箧筼笃筛筚箦筘篓箪简篑箫檐筜签帘篮筹藤箓篯箨籁笼签笾簖篱箩吁粹肃妆粤糁粪粮团粝籴粜丝纟纠纪纣约红纡纥" +
        "纨纫纹纳纽纾纯纰纼纱纮纸级纷纭纴纺䌷扎细绂绁绅纻绍绀绋绐绌终弦组䌹绊经绗结绝绦绔绞络绚给绒绖统丝绛绘绝绢绑绡绠绨绣绤绥䌼捆经继续综缍绿绸绻线绶维绹绾纲网绷缀彩纶" +
        "绺绮绽绰绫绵绲缁紧绯总绿绪绬绱缃缄缂线缉缎缔缗缘缌编缓缅纬缑缈练缏缇致缘绳萦缙缢缒绉缣缊缞缚缜缟缛县纵绦缝缡缩纵缧䌸纤缦絷缕缥总绩绷缫缪纤缯织缮缭绕绣缋绳绘系茧" +
        "缰缳缲缴䍁绎继缤缱䍀缬纩续累缠缨才纤缵缆罐钵䓨坛罂坛挂罚骂罢罗罴羁芈群羟羡义膻习玩翚翘翱翙耧耢圣闻联聪声耸听聩聂职聍听聋肃胁脉胫唇脱脑胀肾胨脶脑肿脚肠腽腘肤䏝胶" +
        "腻胆脍脓脸脐膑脏腊胪脏脔臜卧临台与兴举旧舍铺铺舱舣舰舻艰艳艳艺刍苧苎兹荆庄豆庄茎荚苋果华烟苌莱万莴叶荭着荮苇药荤搜莼莳莅苍荪席盖莲苁荜卜蒌蒋葱茑荫麻藏荨蒇荞荬艺" +
        "莸荛蒉荡芜萧蓣蕰荟蓟芗姜蔷荙莶荐萨熏药䓕苎荠借蓝荩艺药薮䓖蕴苈薯蔼蔺萚蕲芦苏蕴苹藓蔹茏兰蓠萝蔂处虚虏号亏虬萤蛱蜕蚬蚀猬虾虱蜗蛳蚂萤䗖蝼螀蛰蝈螨虮蝉蛲虫蛏蚁蝇虿蝎" +
        "蛴蝾蚝蜡蛎蠹蟏蛊蚕蛮众蔑术胡卫冲衮绔袅里补装里制复裈袆裤裢褛亵裥袯袄裣裆褴袜䙓衬袭襕霸核见觃规觅视觇觉觋觍觎览亲觊觏觐观觑觉览觌观觞觯触讠订讣计讯讧讨讦讱训讪讫" +
        "托记讹讶讼䜣诀讷讻访设许译诉诃诊注证诂诋讵诈诒诏评诐诇诎诅词咏诩询诣试诗诧诟诡诠诘话该详诜诙诖诔诛诓夸志认诳诶诞诱诮语诚诫诬误诰诵诲说说读谁课谇诽谊訚调谄谆谈诿" +
        "请诤诹诼谅论谂谀谍谞谝谥诨谔谛谐谏谕谘讳谙谌讽诸谚谖诺谋谒谓誊诌谎谜谧谑谡谤谦谥讲谢谣谣谟谪谬谫讴谨谩哗䜧证谲讥谮识谯谭谱噪谵译议让谴护诪誉谫读赞变詟䜩雠谗让谰" +
        "谶赞谠谳岂丰竖丰艳猪豮狸猫䝙贝贞贠负财贡贫货贩贪贯责贮贳赀贰贵贬买贷贶费贴贻贸贺贲赂赁贿赅资贾贼赈赊宾赇赒赉赞赐赏赔赓贤卖贱赋赕质赍账赌䞐赖赗剩赚赙购赛赜贽赘赟" +
        "赠赞赝赡赢赆赃赑赎赝赣赃赪赶赵趋趱迹交局践蜷逾踊跄跸迹蹒踪糟跷跶趸踌跻跃踯跞踬蹰跹蹑蹿躜躏躯车轧轨军轪轩轫轭软转轷轸轱轴轵轺轲轶轻轼较辂辁辀载轾辄挽辅轻辆辎辉辋" +
        "辍辊辇辈轮辌辑辏输辐辗舆辒毂辖辕辘转辙轿辚舆轰辔轹轳办辞辫辩农边回递迳这连周进迟游运过达违遥逊递远适遁迟迁选遗辽迈还迩边逻逦郏邮乡郓乡邹邬郧邓郑邻郸邺郐邝酂郦醉" +
        "腌酝丑酝医酱酦酿宴酿衅酾酽释释厘钅钆钇钌钊钉钋针钓钐扣钏钒钗钍钕钎钯钫钘钭钚钠钝钩钤钣钑钞钮钧钙钬钛钪铌铈钶铃钴钹铍钰钸铀钿钾铁钜铊铉铇铋铂钷钳铆铅钺钵钩钲鿭钼" +
        "钽矿铏铰铒铬铪银铳铜铚铣铨铢铭铫铦衔铑铷铱铟铵铥铕铯铐钱铞焊锐销锈锑锉铝锒锌钡铤铗锋铻锊锓铘锄锃锔锇铓铺锐铖锆锂铽铸锍锯钢锞录锖锫锩铔锥锕锟锤锱铮锛锬锭锜钱锦锚" +
        "锠锡炼锢错录锰表铼锝锨锪钔锴锳炼锅镀锷铡钖锻锽锸锲锘锹锾键锶锗钟镁锿镅镑镕锁枪镉锤镈镃钨蓥镏铠铩锼镐镇镒镋镍镓鿔镌镎镞镟链镆镙镠镝铿锵镗镘镛铲镜镖镂錾镚铧镤镪䥽" +
        "锈铙铴镣铹镦镡钟镫镢镨锎锏镄镌镰䦃镯镭铁镮铎铛镱铸鿭镬镔鉴鉴镲锧镴铄镳镥镧钥镵镶镊镩锣钻銮凿䦆长门闩闪闫闬闭开闶闳闰闲闲间闵闸阂关阁阀哄闺闽阃阆闾阅阅阊阉阎阏阍" +
        "阈阌阒板暗闱阔阕阑阇阗阘闿阖阙闯斗关阚阓阐辟阛闼厄坂陉陕升阵阴陈陆险阳堤陧队阶陨际隐随险隐陇隶隶只隽杂虽双雏杂鸡离难云电灵沾霡雾霁雳霭叇灵叆靓静腼靥纼鼗巩绱鞒缰" +
        "鞑鞯韦韧韨韩韪韬韫韭韵响页顶顷项顺顸须顼颂颀颃预顽颁顿颇领颌颉颐颏头颒颊颋颕颔颈颓频赖颓颗题额颚颜颙颛颜显愿颡颠类颟颢顾颤颥显颦颅颞颧风飐飑飒台刮飓飔飏飖飕飗飘" +
        "飙飚飞饣饥饤饦饨饪饫饬饭饮饴饲饱饰饳饺饸饼饷养饵饹饻饽馁饿馂饾余肴馄馃饯馅馆糊糇饧喂馉馇馎饩馈馏馊馌馍馒馐馑馓馈馔饥饶飨餍馋馕马驭冯驮驰驯驲驳驿驱驻驽驹驵驾骀驸" +
        "驶驼驷骂骈骇骃骆骎骏骋骍骓骔骒骑骐骚验骛骗骙䯄骞骘骝腾驺骚骟骡蓦骜骖骠骢驱骅骕骁骣骄验惊驿骤驴骧骥骦骊骉肮髓髅脏体髌髋发发剃松胡须鬓斗闹哄阋斗阄郁鬶魉魇鱼鱽鱾鲀" +
        "鲁鲂鱿鲄鲅鲆鲌鲉鲏鲇鲐鲍鲋鲊鲒鲘鲞鲕䲟鲖鲔鲛鲑鲜鲓鲪鲝鲧鲠鲩鲤鲨鲬鲻鲯鲭鲷鲴鲱鲵鲲鲳鲸鲮鲰鲶鲺鳀鲫鳊鳈鲗鳂䲠鲽鳇鳅鲾鳄鳆鳃鳒鳑鳋鲥鳏䲢鳎鳐鳍鳁鲢鳌鳓鳘鲦鲣鲹鳗鳛" +
        "鳔鳉鳙鳕鳖鳟鳝鳜鳞鲟鲼鲎鲙鳣鳡鳢鲿鲚鳠鳄鲈鲡鸟凫鸠凫鸤凤鸣鸢䴓鸩鸨鸦鸰鸵鸳鸲鸮鸱鸪鸯鸭鸸鸹鸻䴕鸿鸽䴔鸺鸼鹀鹃鹆鹁鹈鹅鹄鹉鹌鹏鹐鹎鹊鹓鹍䴖鸫鹑鹒鸡鹋鹙鹕鹗鹖鹛鹜䴗" +
        "鸧莺鹟鹤鹠鹡鹘鹣鹚鹢鹞鸡䴘鹝鹧鹥鸥鸷鹨鸶鹪鹔鹩鹫鹇鹬鹰鹭鸴䴙㶉鹯鹱鹲鸬鹴鹦鹳鹂鸾卤咸鹾碱盐丽粗麦麸曲麹面面么么黄黉黑默点党黪霉黡黩黾鼋鳌鳖鼍冬鼹齐斋赍齑齿龀龁龂" +
        "龅龇龃龆龄龄出龈啮咬龊龉龋腭龌龙厐庞䶮龚龛龟"
    ).toCharArray()

    init {
        check(hanSource.size == hanTarget.size) { "CJK canonicalization table size mismatch" }
    }

    fun stripHtml(value: String): String =
        if ('<' in value) htmlTags.replace(value, "") else value

    fun foldWidth(value: String): String =
        Normalizer.normalize(stripHtml(value), Normalizer.Form.NFKC)

    /** Expands Japanese iteration mark `々` and folds Traditional/Shinjitai Han to canonical Simplified Han. */
    fun foldCjk(value: String, foldKana: Boolean = false): String {
        if (value.isEmpty()) return value
        val out = StringBuilder(value.length)
        var prevChar = '\u0000'
        for (i in value.indices) {
            var ch = value[i]
            if (ch == '々' && prevChar != '\u0000' && Character.isLetter(prevChar)) {
                ch = prevChar
            }
            if (ch in '\u4E00'..'\u9FA5') {
                val idx = hanSource.binarySearch(ch)
                if (idx >= 0) ch = hanTarget[idx]
            } else if (foldKana && ch in '\u30A1'..'\u30F6') {
                // Fullwidth Katakana -> Hiragana
                ch = (ch.code - 0x60).toChar()
            }
            out.append(ch)
            prevChar = ch
        }
        return out.toString()
    }

    /** Catalog normalization: preserves word boundaries while folding width, case, punctuation, and CJK script. */
    fun normalizeCatalog(value: String, foldCjkScript: Boolean = true, foldKana: Boolean = false): String {
        val folded = foldWidth(value).lowercase(Locale.ROOT)
        val scripted = if (foldCjkScript) foldCjk(folded, foldKana = foldKana) else folded
        return punctuation.replace(scripted, " ").replace(whitespace, " ").trim()
    }

    /** Compact key with all whitespace and punctuation removed, for script/spacing-agnostic matching. */
    fun compactKey(value: String, foldCjkScript: Boolean = true, foldKana: Boolean = true): String {
        val base = foldWidth(value).lowercase(Locale.ROOT)
        val scripted = if (foldCjkScript) foldCjk(base, foldKana = foldKana) else base
        val out = StringBuilder(scripted.length)
        for (ch in scripted) {
            if (Character.isLetterOrDigit(ch)) out.append(ch)
        }
        return out.toString()
    }

    /** Lyric line key for cross-provider timeline verification: strips roles, ruby readings, punctuation, and CJK script variants. */
    fun lyricAlignmentKey(lineText: String): String {
        val unlabelled = rolePrefix.replaceFirst(lineText.trim(), "")
        val widthFolded = foldWidth(unlabelled)
        val withoutReading = inlineReading.replace(widthFolded, "")
        return compactKey(withoutReading, foldCjkScript = true, foldKana = true)
    }

    /** True if the line contains sung lyric text rather than credits, role markers, or placeholders. */
    fun isSungLyricText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || !trimmed.any(Char::isLetterOrDigit)) return false
        if (trimmed in lyricPlaceholders) return false
        if (creditLinePrefix.containsMatchIn(trimmed)) return false
        if (standaloneRoleLabel.matches(trimmed)) return false
        return true
    }

    /**
     * Universal normalized text similarity in [0.0, 1.0] that works equally well for
     * space-delimited Latin text and unspaced CJK text.
     *
     * Blends character bigram Sørensen-Dice with normalized LCS so both typos/swaps
     * and short insertions/omissions are handled smoothly.
     */
    fun textSimilarity(first: String, second: String): Double {
        if (first.isEmpty() || second.isEmpty()) return 0.0
        if (first == second) return 1.0
        val maxLen = maxOf(first.length, second.length)
        if (minOf(first.length, second.length) == 1) {
            return if (first == second) 1.0 else 0.0
        }
        val dice = bigramDice(first, second)
        // Fast path: if strings are long and bigrams barely overlap, avoid LCS cost.
        if (maxLen > 96 || dice < 0.25) return dice
        val lcs = lcsLength(first, second).toDouble() * 2.0 / (first.length + second.length)
        return 0.45 * dice + 0.55 * lcs
    }

    /** Character multiset bigram Sørensen-Dice coefficient in [0.0, 1.0]. */
    fun bigramDice(first: String, second: String): Double {
        if (first.length < 2 || second.length < 2) return if (first == second) 1.0 else 0.0
        val aCount = first.length - 1
        val bCount = second.length - 1
        val counts = HashMap<Int, Int>(aCount * 2)
        for (i in 0 until aCount) {
            val key = (first[i].code shl 16) or first[i + 1].code
            counts[key] = (counts[key] ?: 0) + 1
        }
        var overlap = 0
        for (i in 0 until bCount) {
            val key = (second[i].code shl 16) or second[i + 1].code
            val available = counts[key] ?: 0
            if (available > 0) {
                overlap++
                counts[key] = available - 1
            }
        }
        return (2.0 * overlap) / (aCount + bCount)
    }

    /** Space-optimized O(min(m, n)) longest common subsequence length. */
    private fun lcsLength(first: String, second: String): Int {
        val a = if (first.length >= second.length) first else second
        val b = if (first.length >= second.length) second else first
        var prev = IntArray(b.length + 1)
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            val chA = a[i - 1]
            for (j in 1..b.length) {
                curr[j] = if (chA == b[j - 1]) prev[j - 1] + 1 else maxOf(prev[j], curr[j - 1])
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
