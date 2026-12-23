(() => {
  "use strict";

  const container = document.getElementById("home-writing");
  if (!container || !Array.isArray(window.articlesData)) return;

  const articles = [...window.articlesData]
    .sort((a, b) => new Date(b.date) - new Date(a.date))
    .slice(0, 3);

  function createElement(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text !== undefined) element.textContent = text;
    return element;
  }

  function createCard(article) {
    const href = article.link && article.link !== "#"
      ? article.link
      : `tech.html#article-${article.id}`;
    const external = href.startsWith("http");
    const card = createElement("a", "home-writing-card");
    card.href = href;
    if (external) {
      card.target = "_blank";
      card.rel = "noopener noreferrer";
    }

    const meta = createElement("div", "entry-meta");
    meta.append(
      createElement("span", "tag tag-platform", article.platform),
      createElement("span", "", article.date.replaceAll("-", ".")),
    );
    if (article.isSeries) {
      meta.appendChild(createElement("span", "tag", `${article.children?.length ?? 0} parts`));
    }

    card.append(
      meta,
      createElement("h3", "entry-title", article.title),
      createElement("p", "entry-summary", article.summary),
    );

    const footer = createElement("span", "writing-card-footer");
    footer.append(
      createElement("span", "", article.subCategory),
      createElement("i", external ? "bi bi-arrow-up-right" : "bi bi-archive"),
    );
    card.appendChild(footer);
    return card;
  }

  articles.forEach((article) => container.appendChild(createCard(article)));
})();
