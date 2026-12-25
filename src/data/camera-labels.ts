export type PrefectureId =
  | "hokkaido"
  | "aomori"
  | "iwate"
  | "miyagi"
  | "akita"
  | "yamagata"
  | "fukushima"
  | "ibaraki"
  | "tochigi"
  | "gunma"
  | "saitama"
  | "chiba"
  | "tokyo"
  | "kanagawa"
  | "niigata"
  | "toyama"
  | "ishikawa"
  | "fukui"
  | "yamanashi"
  | "nagano"
  | "gifu"
  | "shizuoka"
  | "aichi"
  | "mie"
  | "shiga"
  | "kyoto"
  | "osaka"
  | "hyogo"
  | "nara"
  | "wakayama"
  | "tottori"
  | "shimane"
  | "okayama"
  | "hiroshima"
  | "yamaguchi"
  | "tokushima"
  | "kagawa"
  | "ehime"
  | "kochi"
  | "fukuoka"
  | "saga"
  | "nagasaki"
  | "kumamoto"
  | "oita"
  | "miyazaki"
  | "kagoshima"
  | "okinawa";

export type RegionId =
  | "all"
  | "hokkaido"
  | "tohoku"
  | "kanto"
  | "chubu"
  | "kinki"
  | "chugoku"
  | "shikoku"
  | "kyushu";

export type CameraKind = "fixed" | "semi" | "mobile" | "osm" | "guide";
export type Accuracy = "survey" | "road" | "approx";
export type CameraStatus = "active" | "maybe-removed";

export type Camera = {
  id: string;
  name: string;
  prefecture: PrefectureId;
  city: string;
  road: string;
  direction: string;
  kind: CameraKind;
  system: string;
  /** Posted road limit near the point, not the speed that triggers a photo. */
  limitKph: number | null;
  lat: number;
  lon: number;
  accuracy: Accuracy;
  status: CameraStatus;
  note: string;
  source: string;
  updated: string;
};

export const PREFECTURE_LABEL: Record<PrefectureId, string> = {
  hokkaido: "北海道",
  aomori: "青森縣",
  iwate: "岩手縣",
  miyagi: "宮城縣",
  akita: "秋田縣",
  yamagata: "山形縣",
  fukushima: "福島縣",
  ibaraki: "茨城縣",
  tochigi: "栃木縣",
  gunma: "群馬縣",
  saitama: "埼玉縣",
  chiba: "千葉縣",
  tokyo: "東京都",
  kanagawa: "神奈川縣",
  niigata: "新潟縣",
  toyama: "富山縣",
  ishikawa: "石川縣",
  fukui: "福井縣",
  yamanashi: "山梨縣",
  nagano: "長野縣",
  gifu: "岐阜縣",
  shizuoka: "靜岡縣",
  aichi: "愛知縣",
  mie: "三重縣",
  shiga: "滋賀縣",
  kyoto: "京都府",
  osaka: "大阪府",
  hyogo: "兵庫縣",
  nara: "奈良縣",
  wakayama: "和歌山縣",
  tottori: "鳥取縣",
  shimane: "島根縣",
  okayama: "岡山縣",
  hiroshima: "廣島縣",
  yamaguchi: "山口縣",
  tokushima: "德島縣",
  kagawa: "香川縣",
  ehime: "愛媛縣",
  kochi: "高知縣",
  fukuoka: "福岡縣",
  saga: "佐賀縣",
  nagasaki: "長崎縣",
  kumamoto: "熊本縣",
  oita: "大分縣",
  miyazaki: "宮崎縣",
  kagoshima: "鹿兒島縣",
  okinawa: "沖繩縣",
};

export const KIND_LABEL: Record<CameraKind, string> = {
  fixed: "固定式",
  semi: "半固定式",
  osm: "地圖標註",
  mobile: "移動式目擊",
  guide: "指南地圖",
};

export const ACCURACY_LABEL: Record<Accuracy, string> = {
  survey: "實測座標",
  road: "吸附道路，約數百公尺",
  approx: "大約位置",
};
