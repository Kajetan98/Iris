// Kompiluje wyrażenia regularne rdzenia tak jak java.util.regex na Androidzie: wzorzec trafia do ICU (RegexPattern)
// z flagami CASE_INSENSITIVE, COMMENTS, MULTILINE, DOTALL i UNIX_LINES (te same bity co w Javie).
// Wejście: plik z AndroidRegexTest (zmienna IRIS_REGEX_DUMP), wiersze "flagi<TAB>wzorzec w hex UTF-8<TAB>nazwa".
// Budowanie: g++ -O1 -o icu_regex_check icu_regex_check.cpp $(pkg-config --cflags --libs icu-i18n icu-uc)
#include <unicode/regex.h>
#include <unicode/unistr.h>
#include <unicode/utypes.h>

#include <fstream>
#include <iostream>
#include <sstream>
#include <string>

static std::string unhex(const std::string& h) {
  std::string out;
  for (size_t i = 0; i + 1 < h.size(); i += 2) out.push_back(static_cast<char>(std::stoi(h.substr(i, 2), nullptr, 16)));
  return out;
}

int main(int argc, char** argv) {
  if (argc != 2) {
    std::cerr << "użycie: icu_regex_check plik.tsv\n";
    return 2;
  }
  std::ifstream in(argv[1]);
  if (!in) {
    std::cerr << "brak pliku " << argv[1] << " (AndroidRegexTest uruchomiony z IRIS_REGEX_DUMP?)\n";
    return 2;
  }
  std::string line;
  int total = 0, bad = 0;
  while (std::getline(in, line)) {
    if (line.empty()) continue;
    std::istringstream ss(line);
    std::string flags, hex, name;
    std::getline(ss, flags, '\t');
    std::getline(ss, hex, '\t');
    std::getline(ss, name, '\t');
    const int icuFlags = std::stoi(flags) & (1 | 2 | 4 | 8 | 32);
    UErrorCode status = U_ZERO_ERROR;
    UParseError pe;
    icu::RegexPattern* p = icu::RegexPattern::compile(icu::UnicodeString::fromUTF8(unhex(hex)), icuFlags, pe, status);
    total++;
    if (U_FAILURE(status)) {
      bad++;
      std::cout << "BŁĄD " << name << ": " << u_errorName(status) << " (znak " << pe.offset << ")\n";
    }
    delete p;
  }
  if (total == 0) {
    std::cerr << "plik bez wyrażeń\n";
    return 2;
  }
  std::cout << "ICU: " << total - bad << " z " << total << " wyrażeń kompiluje się jak na Androidzie\n";
  return bad ? 1 : 0;
}
