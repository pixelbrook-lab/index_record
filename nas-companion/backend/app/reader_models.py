"""Input schemas shared by MCP discovery and runtime validation."""

from __future__ import annotations

from datetime import date, datetime, time, timedelta, timezone
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator

Platform = Annotated[str, Field(pattern=r"^[a-zA-Z0-9_+-]{1,64}$")]
ContentId = Annotated[
    str, Field(min_length=1, max_length=512, pattern=r"^[^\s\x00-\x1f]+$")
]
Query = Annotated[str, Field(min_length=1, max_length=160)]
Version = Annotated[int, Field(ge=1, le=2**52)]
ZONE = timezone(timedelta(hours=8))


class Input(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True, strict=True)


class Page(Input):
    page: int = Field(
        default=0,
        ge=0,
        le=100_000,
        description="页码，从 0 开始。翻页时保持其他条件不变。",
    )
    size: int = Field(
        default=6, ge=1, le=15, description="每页条数。先少量检索，再按需展开。"
    )


class Period(Input):
    start: str | None = Field(
        default=None,
        pattern=r"^\d{4}-\d\d-\d\d$",
        description="开始日期，含当天，按北京时间。",
    )
    end: str | None = Field(
        default=None,
        pattern=r"^\d{4}-\d\d-\d\d$",
        description="结束日期，含当天，按北京时间。",
    )

    def interval(self) -> tuple[int, int]:
        def midnight(s: str) -> datetime:
            return datetime.combine(date.fromisoformat(s), time.min, tzinfo=ZONE)

        left = int(midnight(self.start).timestamp() * 1000) if self.start else 0
        right = (
            int((midnight(self.end) + timedelta(days=1)).timestamp() * 1000)
            if self.end
            else 253402300800000
        )
        if left >= right:
            raise ValueError("起止日期顺序不正确")
        return left, right

    @model_validator(mode="after")
    def validate_period(self):
        try:
            self.interval()
        except (OverflowError, OSError, ValueError) as exc:
            raise ValueError("请检查日期及先后顺序") from exc
        return self


class Search(Period, Page):
    query: Query = Field(
        description="原文关键词。默认同时检索正文和 OCR，评论也参与召回。"
    )
    platform: Platform | None = None
    record_type: Annotated[str, Field(min_length=1, max_length=80)] | None = None
    author: Query | None = None
    mode: Literal["exact", "text", "ocr", "hybrid", "semantic", "visual"] = Field(
        default="exact",
        description="exact 为正文和 OCR。hybrid 加入向量。visual 仅用文字找图，返回相关记录，不含原图。",
    )
    group: Literal["topic", "record"] = Field(
        default="topic", description="同一讨论默认只占一项，逐条查找时选 record。"
    )
    primary_only: bool = False
    starred_only: bool = False
    with_images: bool = False
    tag: Annotated[str, Field(min_length=1, max_length=32)] | None = None
    sort: Literal["relevance", "capture_desc", "publish_desc"] = "relevance"

    @model_validator(mode="after")
    def window(self):
        if self.size * self.page >= 600:
            raise ValueError("请按平台或时间缩小结果范围")
        return self


class Target(Input):
    platform: Platform = Field(description="来源平台，沿用检索结果中的 platform。")
    platform_id: ContentId = Field(
        description="平台内容标识，沿用检索返回的 platform_id，勿使用数据库行号。"
    )


class Section(Input):
    offset: int = Field(
        default=0,
        ge=0,
        le=100_000_000,
        description="字符起点。继续阅读用上次返回的 next_offset。",
    )
    length: int = Field(default=2400, ge=120, le=8000, description="最多返回的字符数。")


class Read(Target, Section):
    pass


class Ocr(Target, Section):
    image: int = Field(default=1, ge=1, le=10000, description="配图序号，从 1 开始。")
    size: int = Field(
        default=3,
        ge=1,
        le=8,
        description="连续读取几张。单图文字跨段时用同一序号及 next_offset。",
    )


class Discussion(Target, Page):
    view: Literal["members", "replies", "references", "backlinks", "all"] = Field(
        default="members",
        description="同题回答或楼层、回复树、引用来源、反向引用或全部。",
    )
    query: Query | None = None
    author_id: Query | None = None
    floor: int | None = Field(default=None, ge=0, le=2**31 - 1)
    locate: ContentId | None = Field(default=None, description="定位所在页的回复标识。")
    sort: Literal["default", "capture_desc", "publish_desc", "votes"] = "default"
    since_ms: int | None = Field(
        default=None,
        ge=0,
        le=253402300799999,
        description="只列采集时间晚于此毫秒时间戳的内容，与阅读状态无关。",
    )


class History(Target, Page, Section):
    version: Version | None = Field(
        default=None, description="不填时列版本，填入本工具返回的 version 后阅读该版。"
    )
    compare_to: Version | None = Field(
        default=None,
        description="与 version 同时使用，显示从 version 到 compare_to 的文本变化。",
    )

    @model_validator(mode="after")
    def check_comparison(self):
        if self.compare_to is not None and self.version is None:
            raise ValueError("先指定要比较的版本")
        return self


class HistoricalSearch(Period, Page):
    query: Query
    platform: Platform | None = None


class Interests(Page):
    scope: Literal["followed", "repeated"] = Field(
        default="followed", description="手动关注或按主动访问推导的近期复访。"
    )


class Changes(Page):
    platform: Platform
    topic_id: ContentId = Field(
        description="用 interests 的主题编号 topic_id 查询该关注主题的新到及补录内容。"
    )


class Projects(Page):
    query: Query | None = Field(
        default=None, description="仓库名、账号、来源标题或来源正文关键词。"
    )
    platform: Platform | None = None
    include_comments: bool = True


class Recap(Period):
    platform: Platform | None = None


class Picture(Target):
    image: int = Field(
        ge=1,
        le=10000,
        description="已收录的配图序号，从 1 开始。仅在用户明确要求查看这张原图时调用。",
    )


class ByUrl(Input):
    url: str = Field(min_length=9, max_length=2048, pattern=r"^https?://[^\s]+$")
    size: int = Field(6, ge=1, le=15)


class ByPicture(Target):
    image: int = Field(
        1, ge=1, le=10000, description="已收录正文的配图序号，从 1 开始。"
    )
    size: int = Field(5, ge=1, le=8)


class Branch(Target, Page):
    mode: Literal["all", "updates", "new", "late"] = "all"
    filter_by: Literal["all", "author", "images", "links", "long", "versions"] = "all"
    since_ms: int = Field(0, ge=0, le=253402300799999)


class Resource(Page):
    query: Query | None = None
    category: (
        Literal[
            "github",
            "code",
            "docker",
            "model",
            "paper",
            "file",
            "cloud",
            "video",
            "web",
        ]
        | None
    ) = None
    platform: Platform | None = None


class Collection(Page):
    folder_id: int | None = Field(
        None,
        ge=1,
        le=2**52,
        description="省略时列专题，填写时只读该专题的固定与规则命中。",
    )


class Timeline(Target, Page, Period):
    pass


class Diff(Page, Period):
    platform: Platform | None = None
    followed_only: bool = True


class Clue(Search):
    query: Query | None = Field(
        None, description="可选。无关键词时可按日期、平台或作者回看。"
    )

    @model_validator(mode="after")
    def enough_clues(self):
        if not any(
            (
                self.query,
                self.start,
                self.end,
                self.platform,
                self.author,
                self.tag,
                self.starred_only,
            )
        ):
            raise ValueError("至少给出一个查找线索")
        return self


class Evidence(Search):
    size: int = Field(4, ge=1, le=6)
    group: Literal["topic", "record"] = "record"
    length: int = Field(480, ge=120, le=900)


class Related(Target, Page):
    other_platforms_only: bool = False


class Annual(Input):
    year: int = Field(ge=1970, le=9998)


TOOLS = {
    "status": (
        Input,
        "查看资料覆盖日期、索引就绪状态和当前只读权限。没有命中时先检查收录范围。",
    ),
    "search": (
        Search,
        "检索小茵归档。先查少量候选，再用 read 或 discussion 取证。日期筛选最近采集时间。",
    ),
    "read": (
        Read,
        "分段读取已归档原文，返回可见状态、出处、偏移及配图数量。不会推进阅读进度。",
    ),
    "ocr": (
        Ocr,
        "按原文中的图片顺序读取已有 OCR 文字和缺图状态，不下载图片，不发起识别。",
    ),
    "discussion": (
        Discussion,
        "展开同题回答、评论、楼层、引用或反向引用。上文不全会标明，缺席不等于删除。",
    ),
    "history": (
        History,
        "按稳定内容标识列历史、读指定版本或比较两版正文。未确认的差异不代表作者编辑。",
    ),
    "search_history": (
        HistoricalSearch,
        "搜索曾经收录的旧文字，包括已被当前内容替换的段落。按历史采集日期筛选。",
    ),
    "interests": (
        Interests,
        "分页列出特别关注或反复打开的主题。采集批次、翻页和本次工具查询均不算打开。",
    ),
    "changes": (
        Changes,
        "只读列出关注主题未读的新内容和补录，既不标为已读，也不改变上次位置。",
    ),
    "projects": (
        Projects,
        "从已归档的帖子及评论链接归并 GitHub 候选仓库。保留来源，不联网核验或推测用途。",
    ),
    "recap": (
        Recap,
        "按日期直接统计归档、去重主内容、文本版本和主动访问。不要把收录数当成阅读数。",
    ),
    "find_by_clue": (
        Clue,
        "组合平台、日期、作者、关键词及图片条件。没有关键词时按收录时间倒序筛选。",
    ),
    "find_by_url": (ByUrl, "在原帖与已收录正文中匹配网址。不访问外网，不展开短链。"),
    "related": (
        Related,
        "查找共享项目、外链或同一张已保存图片的记录，逐条给出关联依据。",
    ),
    "thread_digest": (
        Branch,
        "汇总当前讨论的楼主、配图、链接和变更数量，返回可核查的楼层和片段。",
    ),
    "branch_updates": (
        Branch,
        "沿回复和引用追踪指定楼层。mode=updates 只看未读，new 看新到，late 看补录。",
    ),
    "resource_search": (
        Resource,
        "按类别、关键词和平台找项目、文档、模型等链接，附引用所在记录。",
    ),
    "topic_timeline": (Timeline, "按采集时间列同一讨论的历史版本，连续相同文字合并。"),
    "collection_read": (
        Collection,
        "列出本资料库的专题，或用 folder_id 读专题收录内容。不含私人批注。",
    ),
    "archive_diff": (
        Diff,
        "按采集日期查文字版本变化，默认只看已关注讨论。内容变化不代表原作者改动。",
    ),
    "evidence_pack": (
        Evidence,
        "组合检索与原文上下文、OCR、版本依据，按来源去重。返回可复核的片段和定位信息。",
    ),
    "annual_review": (
        Annual,
        "按北京时间汇总 12 个月的收录、主动打开、复访和代表主题。",
    ),
}
PICTURE_SEARCH_TOOL = (
    ByPicture,
    "按已归档配图查相同文件及近似图片的出处。只在本机匹配，不回传图像。",
)
IMAGE_TOOL = (
    Picture,
    "读取单张已归档原图。仅对显式开启原图权限的凭证可见，不向原站请求。",
)
